// JNI wrapper around llama.cpp for the Jav brain (jav.brain.LlamaNative).
//
// One model + one context per handle, one conversation at a time (sequence 0). The prompt is split in a
// "prefix" (system prompt: persona, rules, devices, examples) and a "suffix" (conversation + new transcript).
// Two model states are kept in RAM:
//   1. after the prefix (valid while the system prompt doesn't change),
//   2. after the last request's whole prompt: the next request usually starts with that text (same
//      conversation + the assistant's answer + a new transcript), so only the new part is processed.
// Restoring snapshots (instead of trimming the KV cache) also works for hybrid/recurrent models like Qwen3.5.
#include <jni.h>
#include <llama.h>
#include <mtmd.h>
#include <mtmd-helper.h>

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace {

struct Jav {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    std::string prefix;              // text of the cached prefix
    std::vector<uint8_t> state;      // sequence 0 after the prefix
    int prefix_tokens = 0;
    std::string conv;                // suffix text of the last request (after `prefix`)
    std::vector<uint8_t> conv_state; // sequence 0 after prefix + conv
    int conv_tokens = 0;             // positions used by prefix + conv
};

long long now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

std::string jstr(JNIEnv * env, jstring s) {
    if (!s) return {};
    // GetStringUTFChars gives "modified UTF-8"; get the bytes of a real UTF-8 encoding instead.
    jclass cls = env->GetObjectClass(s);
    jmethodID getBytes = env->GetMethodID(cls, "getBytes", "(Ljava/lang/String;)[B");
    jstring enc = env->NewStringUTF("UTF-8");
    auto arr = (jbyteArray) env->CallObjectMethod(s, getBytes, enc);
    jsize n = env->GetArrayLength(arr);
    std::string out(n, '\0');
    env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(&out[0]));
    env->DeleteLocalRef(arr); env->DeleteLocalRef(enc); env->DeleteLocalRef(cls);
    return out;
}

jstring utf8(JNIEnv * env, const std::string & s) {
    jbyteArray arr = env->NewByteArray((jsize) s.size());
    env->SetByteArrayRegion(arr, 0, (jsize) s.size(), reinterpret_cast<const jbyte *>(s.data()));
    jclass strCls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(strCls, "<init>", "([BLjava/lang/String;)V");
    jstring enc = env->NewStringUTF("UTF-8");
    auto out = (jstring) env->NewObject(strCls, ctor, arr, enc);
    env->DeleteLocalRef(arr); env->DeleteLocalRef(enc); env->DeleteLocalRef(strCls);
    return out;
}

std::string esc(const std::string & s) {
    std::string o;
    for (unsigned char c : s) {
        switch (c) {
            case '"': o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            case '\r': o += "\\r"; break;
            case '\t': o += "\\t"; break;
            default:
                if (c < 0x20) { char b[8]; snprintf(b, sizeof b, "\\u%04x", c); o += b; } else o += (char) c;
        }
    }
    return o;
}

std::vector<llama_token> tokenize(const llama_vocab * vocab, const std::string & text, bool add_special) {
    int n = -llama_tokenize(vocab, text.data(), (int32_t) text.size(), nullptr, 0, add_special, true);
    std::vector<llama_token> toks(n);
    if (n > 0 && llama_tokenize(vocab, text.data(), (int32_t) text.size(), toks.data(), n, add_special, true) < 0) toks.clear();
    return toks;
}

// Feeds tokens in batches of n_batch. Returns false on error.
bool feed(Jav * j, std::vector<llama_token> & toks) {
    const int nb = (int) llama_n_batch(j->ctx);
    for (size_t i = 0; i < toks.size(); i += nb) {
        int n = (int) std::min(toks.size() - i, (size_t) nb);
        if (llama_decode(j->ctx, llama_batch_get_one(toks.data() + i, n)) != 0) return false;
    }
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_jav_brain_LlamaNative_init(JNIEnv * env, jobject, jstring jpath, jint nCtx, jint nThreads, jint gpuLayers) {
    static bool backend = false;
    if (!backend) { llama_backend_init(); backend = true; }
    std::string path = jstr(env, jpath);
    auto mp = llama_model_default_params();
    mp.n_gpu_layers = gpuLayers < 0 ? 999 : gpuLayers;   // ignored by a CPU-only build
    llama_model * model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) return 0;
    auto cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) nCtx;
    // NPU (Hexagon) wants big batches for the prompt; harmless on the GPU. CPU: 512.
    cp.n_batch = gpuLayers != 0 ? 1024 : 512;
    cp.n_ubatch = gpuLayers != 0 ? 1024 : 512;
    cp.n_seq_max = 1;
    cp.n_threads = nThreads;
    cp.n_threads_batch = nThreads;
    llama_context * ctx = llama_init_from_model(model, cp);
    if (!ctx) { llama_model_free(model); return 0; }
    auto * j = new Jav();
    j->model = model; j->ctx = ctx; j->vocab = llama_model_get_vocab(model);
    return reinterpret_cast<jlong>(j);
}

JNIEXPORT void JNICALL Java_jav_brain_LlamaNative_free(JNIEnv *, jobject, jlong h) {
    auto * j = reinterpret_cast<Jav *>(h);
    if (!j) return;
    llama_free(j->ctx);
    llama_model_free(j->model);
    delete j;
}

JNIEXPORT jint JNICALL Java_jav_brain_LlamaNative_countTokens(JNIEnv * env, jobject, jlong h, jstring jtext) {
    auto * j = reinterpret_cast<Jav *>(h);
    if (!j) return -1;
    return (jint) tokenize(j->vocab, jstr(env, jtext), llama_vocab_get_add_bos(j->vocab)).size();
}

JNIEXPORT jstring JNICALL Java_jav_brain_LlamaNative_systemInfo(JNIEnv * env, jobject) {
    return env->NewStringUTF(llama_print_system_info());
}

/**
 * Generates a reply. Returns JSON:
 *   {"text","promptTokens","prefixTokens","prefixCached","promptMs","genTokens","genMs","stopped","error"}
 * callback: object with `boolean onPiece(byte[] utf8)`; return false to stop.
 */
JNIEXPORT jstring JNICALL Java_jav_brain_LlamaNative_complete(
        JNIEnv * env, jobject, jlong h, jstring jprefix, jstring jsuffix, jstring jgrammar,
        jint maxTokens, jfloat temperature, jobject callback) {
    auto * j = reinterpret_cast<Jav *>(h);
    std::string prefix = jstr(env, jprefix), suffix = jstr(env, jsuffix), grammar = jstr(env, jgrammar);
    jclass cbCls = env->GetObjectClass(callback);
    jmethodID onPiece = env->GetMethodID(cbCls, "onPiece", "([B)Z");

    std::string err, text;
    int promptTokens = 0, genTokens = 0;
    bool cached = false, stopped = false;
    long long t0 = now_ms(), tPrompt = 0, tGen = 0;
    llama_memory_t mem = llama_get_memory(j->ctx);

    // 1. Restore the longest cached state that the prompt starts with.
    int cache = 0, n_past = 0;
    std::string rest = suffix;
    auto restore = [&](std::vector<uint8_t> & st) {
        llama_memory_clear(mem, true);
        if (llama_state_seq_set_data(j->ctx, st.data(), st.size(), 0) == 0) { st.clear(); return false; }
        return true;
    };
    if (!j->conv_state.empty() && prefix == j->prefix && suffix.compare(0, j->conv.size(), j->conv) == 0 && restore(j->conv_state)) {
        cache = 2; n_past = j->conv_tokens; rest = suffix.substr(j->conv.size());
    } else if (!j->state.empty() && prefix == j->prefix && restore(j->state)) {
        cache = 1; n_past = j->prefix_tokens;
    } else {
        llama_memory_clear(mem, true);
        j->conv_state.clear(); j->conv.clear();
        auto toks = tokenize(j->vocab, prefix, llama_vocab_get_add_bos(j->vocab));
        if ((int) toks.size() + maxTokens > (int) llama_n_ctx(j->ctx))
            err = "the instructions are too long for the context window (" + std::to_string(toks.size()) + " tokens of " + std::to_string(llama_n_ctx(j->ctx)) + ")";
        else if (!feed(j, toks)) err = "prefix decode failed (" + std::to_string(toks.size()) + " tokens)";
        else {
            j->prefix = prefix;
            j->prefix_tokens = n_past = (int) toks.size();
            j->state.resize(llama_state_seq_get_size(j->ctx, 0));
            j->state.resize(llama_state_seq_get_data(j->ctx, j->state.data(), j->state.size(), 0));
            promptTokens += (int) toks.size();
        }
    }
    cached = cache > 0;

    // 2. The new part of the prompt; then remember the state after it for the next request.
    if (err.empty() && !rest.empty()) {
        auto toks = tokenize(j->vocab, rest, false);
        promptTokens += (int) toks.size();
        if (n_past + (int) toks.size() + maxTokens > (int) llama_n_ctx(j->ctx)) err = "prompt too long for the context window";
        else if (!feed(j, toks)) err = "prompt decode failed";
        else n_past += (int) toks.size();
    }
    if (err.empty() && !suffix.empty()) {
        j->conv = suffix;
        j->conv_tokens = n_past;
        j->conv_state.resize(llama_state_seq_get_size(j->ctx, 0));
        j->conv_state.resize(llama_state_seq_get_data(j->ctx, j->conv_state.data(), j->conv_state.size(), 0));
    }
    tPrompt = now_ms() - t0;

    // 3. Generate. Greedy (temperature 0) with a grammar: take the best token and check only that one against the
    // grammar; the full grammar pass over the whole vocabulary (~248k tokens for Qwen) runs only when it's rejected.
    if (err.empty()) {
        llama_sampler * grammarSmpl = nullptr;
        if (!grammar.empty()) {
            grammarSmpl = llama_sampler_init_grammar(j->vocab, grammar.c_str(), "root");
            if (!grammarSmpl) err = "grammar did not parse";
        }
        llama_sampler * rnd = nullptr;   // temperature > 0 only
        if (temperature > 0.0f) {
            rnd = llama_sampler_chain_init(llama_sampler_chain_default_params());
            llama_sampler_chain_add(rnd, llama_sampler_init_temp(temperature));
            llama_sampler_chain_add(rnd, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
        }
        const int nVocab = llama_vocab_n_tokens(j->vocab);
        std::vector<llama_token_data> cands(nVocab);
        long long t1 = now_ms();
        char buf[256];
        while (err.empty() && genTokens < maxTokens && n_past + genTokens < (int) llama_n_ctx(j->ctx)) {
            const float * logits = llama_get_logits_ith(j->ctx, -1);
            llama_token id = 0;
            if (rnd == nullptr) {
                for (int t = 1; t < nVocab; ++t) if (logits[t] > logits[id]) id = t;
                bool ok = true;
                if (grammarSmpl) {
                    llama_token_data one = { id, logits[id], 0.0f };
                    llama_token_data_array single = { &one, 1, -1, false };
                    llama_sampler_apply(grammarSmpl, &single);
                    ok = single.data[0].logit != -INFINITY;
                }
                if (!ok) {   // the best token breaks the grammar: best among the allowed ones
                    for (int t = 0; t < nVocab; ++t) cands[t] = { t, logits[t], 0.0f };
                    llama_token_data_array all = { cands.data(), (size_t) nVocab, -1, false };
                    llama_sampler_apply(grammarSmpl, &all);
                    int best = -1;
                    for (size_t k = 0; k < all.size; ++k)
                        if (all.data[k].logit != -INFINITY && (best < 0 || all.data[k].logit > all.data[best].logit)) best = (int) k;
                    if (best < 0) { err = "grammar allows no token"; break; }
                    id = all.data[best].id;
                }
            } else {
                for (int t = 0; t < nVocab; ++t) cands[t] = { t, logits[t], 0.0f };
                llama_token_data_array all = { cands.data(), (size_t) nVocab, -1, false };
                if (grammarSmpl) llama_sampler_apply(grammarSmpl, &all);
                llama_sampler_apply(rnd, &all);
                id = all.data[all.selected].id;
            }
            if (grammarSmpl) llama_sampler_accept(grammarSmpl, id);
            if (llama_vocab_is_eog(j->vocab, id)) break;
            int n = llama_token_to_piece(j->vocab, id, buf, sizeof buf, 0, false);
            genTokens++;
            if (n > 0) {
                text.append(buf, n);
                jbyteArray arr = env->NewByteArray(n);
                env->SetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(buf));
                jboolean go = env->CallBooleanMethod(callback, onPiece, arr);
                env->DeleteLocalRef(arr);
                if (env->ExceptionCheck()) { env->ExceptionClear(); err = "callback threw"; break; }
                if (!go) { stopped = true; break; }
            }
            if (llama_decode(j->ctx, llama_batch_get_one(&id, 1)) != 0) { err = "decode failed while generating"; break; }
        }
        tGen = now_ms() - t1;
        if (grammarSmpl) llama_sampler_free(grammarSmpl);
        if (rnd) llama_sampler_free(rnd);
    }

    std::string json = "{\"text\":\"" + esc(text) + "\",\"promptTokens\":" + std::to_string(promptTokens) +
        ",\"prefixTokens\":" + std::to_string(j->prefix_tokens) + ",\"prefixCached\":" + (cached ? "true" : "false") +
        ",\"cache\":" + std::to_string(cache) + ",\"cachedTokens\":" + std::to_string(cache == 2 ? j->conv_tokens : cache == 1 ? j->prefix_tokens : 0) +
        ",\"stateBytes\":" + std::to_string(j->state.size() + j->conv_state.size()) +
        ",\"promptMs\":" + std::to_string(tPrompt) + ",\"genTokens\":" + std::to_string(genTokens) +
        ",\"genMs\":" + std::to_string(tGen) + ",\"stopped\":" + (stopped ? "true" : "false") +
        (err.empty() ? "" : ",\"error\":\"" + esc(err) + "\"") + "}";
    env->DeleteLocalRef(cbCls);
    return utf8(env, json);
}

// ---------------------------------------------------------------------------------------------------- vision
// Image questions ("what's on my screen?"): the vision encoder (mmproj) + a context of its own on the same model, so
// the conversation's cached state is untouched. One image + one question in, a text answer out.

struct JavVision {
    Jav * j = nullptr;
    mtmd_context * mctx = nullptr;
    int n_ctx = 4096;
    int threads = 4;
    bool gpu = false;
};

JNIEXPORT jlong JNICALL Java_jav_brain_LlamaNative_visionInit(JNIEnv * env, jobject, jlong h, jstring jmmproj, jboolean useGpu,
                                                              jint nThreads, jint maxImageTokens) {
    auto * j = reinterpret_cast<Jav *>(h);
    if (!j) return 0;
    std::string path = jstr(env, jmmproj);
    auto mp = mtmd_context_params_default();
    mp.use_gpu = useGpu == JNI_TRUE;
    mp.n_threads = nThreads;
    mp.print_timings = false;
    mp.warmup = false;
    if (maxImageTokens > 0) mp.image_max_tokens = maxImageTokens;
    mtmd_context * m = mtmd_init_from_file(path.c_str(), j->model, mp);
    if (!m) return 0;
    if (!mtmd_support_vision(m)) { mtmd_free(m); return 0; }
    auto * v = new JavVision();
    v->j = j; v->mctx = m; v->threads = nThreads; v->gpu = useGpu == JNI_TRUE;
    return reinterpret_cast<jlong>(v);
}

JNIEXPORT void JNICALL Java_jav_brain_LlamaNative_visionFree(JNIEnv *, jobject, jlong vh) {
    auto * v = reinterpret_cast<JavVision *>(vh);
    if (!v) return;
    mtmd_free(v->mctx);
    delete v;
}

/**
 * prompt: the whole ChatML text with "<__image__>" where the image goes. Returns JSON
 * {"text","imageTokens","promptMs","genMs","genTokens","error"}.
 */
JNIEXPORT jstring JNICALL Java_jav_brain_LlamaNative_visionAsk(JNIEnv * env, jobject, jlong vh, jstring jimage, jstring jprompt, jint maxTokens) {
    auto * v = reinterpret_cast<JavVision *>(vh);
    std::string image = jstr(env, jimage), prompt = jstr(env, jprompt), err, text;
    long long t0 = now_ms(), tPrompt = 0, tGen = 0;
    int genTokens = 0; size_t imageTokens = 0;
    const std::string mark = "<__image__>";
    size_t at = prompt.find(mark);
    if (at != std::string::npos) prompt.replace(at, mark.size(), mtmd_default_marker());

    auto cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) v->n_ctx;
    cp.n_batch = 1024; cp.n_ubatch = 1024;
    cp.n_seq_max = 1;
    cp.n_threads = v->threads; cp.n_threads_batch = v->threads;
    llama_context * ctx = llama_init_from_model(v->j->model, cp);
    mtmd_bitmap * bmp = nullptr;
    mtmd_input_chunks * chunks = nullptr;
    if (!ctx) err = "could not make a context for the image";
    if (err.empty()) {
        auto w = mtmd_helper_bitmap_init_from_file(v->mctx, image.c_str(), false, mtmd_helper_init_opt_default());
        bmp = w.bitmap;
        if (!bmp) err = "could not read the image";
    }
    llama_pos n_past = 0;
    if (err.empty()) {
        chunks = mtmd_input_chunks_init();
        mtmd_input_text in = { prompt.c_str(), prompt.size(), true, true };
        const mtmd_bitmap * bmps[] = { bmp };
        if (mtmd_tokenize(v->mctx, chunks, &in, bmps, 1) != 0) err = "could not tokenize the image prompt";
        else {
            imageTokens = mtmd_helper_get_n_tokens(chunks);
            if ((int) imageTokens + maxTokens > v->n_ctx) err = "image too large for the context";
            else if (mtmd_helper_eval_chunks(v->mctx, ctx, chunks, 0, 0, (int32_t) cp.n_batch, true, &n_past) != 0) err = "image encode failed";
        }
    }
    tPrompt = now_ms() - t0;
    if (err.empty()) {
        const llama_vocab * vocab = v->j->vocab;
        const int nVocab = llama_vocab_n_tokens(vocab);
        long long t1 = now_ms();
        char buf[256];
        while (genTokens < maxTokens && n_past < v->n_ctx) {
            const float * logits = llama_get_logits_ith(ctx, -1);
            llama_token id = 0;
            for (int t = 1; t < nVocab; ++t) if (logits[t] > logits[id]) id = t;
            if (llama_vocab_is_eog(vocab, id)) break;
            int n = llama_token_to_piece(vocab, id, buf, sizeof buf, 0, false);
            if (n > 0) text.append(buf, n);
            genTokens++;
            if (llama_decode(ctx, llama_batch_get_one(&id, 1)) != 0) { err = "decode failed while answering"; break; }
            n_past++;
        }
        tGen = now_ms() - t1;
    }
    if (chunks) mtmd_input_chunks_free(chunks);
    if (bmp) mtmd_bitmap_free(bmp);
    if (ctx) llama_free(ctx);
    std::string json = "{\"text\":\"" + esc(text) + "\",\"imageTokens\":" + std::to_string(imageTokens) +
        ",\"promptMs\":" + std::to_string(tPrompt) + ",\"genMs\":" + std::to_string(tGen) + ",\"genTokens\":" + std::to_string(genTokens) +
        (err.empty() ? "" : ",\"error\":\"" + esc(err) + "\"") + "}";
    return utf8(env, json);
}

}  // extern "C"
