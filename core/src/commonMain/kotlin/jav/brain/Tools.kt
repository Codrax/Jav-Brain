package jav.brain

import kotlinx.serialization.Serializable

/** A device the brain can act on, as the proxy reports it. */
@Serializable
data class DeviceInfo(
    val uuid: String,
    val name: String,
    val platform: String? = null,
    val connected: Boolean = false,
    val capabilities: List<String> = emptyList(),
    /** Every enabled + available action ("browser.open", …), from the device's capabilities action. */
    val actions: List<String> = emptyList(),
    /** Hardware name the device reports ("samsung SM-S911B"). */
    val model: String? = null,
) {
    /** "computer" / "phone" for the prompt, so "my PC" and "my phone" can be matched to names like "S23". */
    val kind get() = when (platform?.lowercase()) {
        "android", "ios" -> "phone"
        "linux", "windows", "macos", "mac" -> "computer"
        "knowledge" -> "long-term knowledge"
        "workflows" -> "the owner's workflows"
        "email" -> "the owner's email accounts"
        "matrix" -> "the owner's Matrix chats"
        "caldav" -> "the owner's calendars, tasks and contacts (CalDAV)"
        "brain" -> "Jav"
        "self" -> "self"
        else -> "device"
    }
}

/** How to call the DCM actions (Jav-DCM/PROTOCOL.md). The model only sees actions the device has. */
object ActionHints {
    /** Arguments with a fixed set of values: the grammar allows exactly these (a small model invents others). */
    /** Arguments that must be exactly these string keys, in this order (the device also takes others). */
    /**
     * GBNF for some string args instead of any text (the 4B filled empty ones with "}}],"): random.generate's count is
     * digits, its kind one of [Generate.KINDS], length and chars short plain words.
     */
    val argGrammar: Map<String, Map<String, String>> = workflowGrammar + mapOf(
        "random.generate" to mapOf(
            "kind" to "( " + Generate.KINDS.joinToString(" | ") { "\"\\\"$it\\\"\"" } + " )",
            "count" to "\"\\\"\" [0-9]{0,4} \"\\\"\"",
            "length" to "\"\\\"\" [0-9a-z -]{0,16} \"\\\"\"",
            "chars" to "\"\\\"\" [a-z ,]{0,48} \"\\\"\"",
        ),
    )

    /** Workflow edits (owner: the 4B filled a step number with "}}],"): numbers are digits, step text has no brackets. */
    private val wfNum get() = "\"\\\"\" [0-9]{1,3} \"\\\"\""
    private val wfText get() = "\"\\\"\" ( [^\"\\\\{}\\[\\]\\x7F\\x00-\\x1F] | \"\\\\n\" )+ \"\\\"\""
    /** Whole-workflow saves may hold steps as they were shown ("run media.key {key: pause} on PC"): braces allowed. */
    private val wfLines get() = "\"\\\"\" ( [^\"\\\\\\[\\]\\x7F\\x00-\\x1F] | \"\\\\n\" )+ \"\\\"\""
    private val workflowGrammar: Map<String, Map<String, String>> get() = mapOf(
        "workflows.add_step" to mapOf("step" to wfText, "at" to "\"\\\"\" [0-9]{0,3} \"\\\"\""),
        "workflows.change_step" to mapOf("number" to wfNum, "step" to wfText),
        "workflows.remove_step" to mapOf("number" to wfNum),
        "workflows.move_step" to mapOf("from" to wfNum, "to" to wfNum),
        "workflows.create" to mapOf("steps" to wfLines),
        "workflows.set" to mapOf("steps" to wfLines),
    )

    val stringArgs: Map<String, List<String>> = mapOf(
        "launch.app" to listOf("name"), "launch.open" to listOf("path"), "picture.look" to listOf("path", "question"),
        "knowledge.remember" to listOf("fact"),
        "time.wait" to listOf("seconds"), "time.in" to listOf("place"),
        "timer.settimer" to listOf("length", "label"), "timer.stoptimer" to listOf("label", "all"), "time.wait_until" to listOf("condition", "check", "device", "every", "max"),
        "workflows.run" to listOf("name"), "workflows.get" to listOf("name"), "workflows.delete" to listOf("name"),
        "workflows.rename" to listOf("name", "to"), "workflows.duplicate" to listOf("name", "to"),
        "workflows.create" to listOf("name", "steps"), "workflows.set" to listOf("name", "steps"), "workflows.import" to listOf("path", "name"), "workflows.add_step" to listOf("name", "step", "at"),
        "workflows.change_step" to listOf("name", "number", "step"), "workflows.remove_step" to listOf("name", "number"),
        "workflows.move_step" to listOf("name", "from", "to"), "workflows.export" to listOf("name", "path"),
        "workflows.schedule" to listOf("name", "when"), "workflows.devices" to listOf("name", "devices"), "workflows.enable" to listOf("name", "enabled"),
        "ai.tell" to listOf("text"),
        "android.createtask" to listOf("title", "due", "reminder", "notes", "priority", "list"), "android.viewtasks" to listOf("search", "done", "list"),
        "android.edittask" to listOf("task", "list", "title", "due", "reminder", "notes", "priority", "move_to"), "android.completetask" to listOf("task", "done", "list"),
        "calendar.viewevents" to listOf("from", "to", "search", "calendar"), "calendar.viewevent" to listOf("event", "calendar"),
        "calendar.createevent" to listOf("title", "start", "end", "location", "notes", "reminders", "calendar"),
        "calendar.editevent" to listOf("event", "calendar", "title", "start", "end", "location", "notes", "move_to", "reminders", "add_reminders", "remove_reminders"),
        "calendar.deleteevent" to listOf("event", "calendar"), "android.deletetask" to listOf("task", "list"),
        // The phone's alarms (Jav-DCM Alarms.kt): through the clock app.
        "alarm.createalarm" to listOf("time", "date", "repeat", "label", "vibrate"), "alarm.editalarm" to listOf("time", "label", "newTime", "newDate", "newLabel", "repeat"),
        "alarm.deletealarm" to listOf("time", "label", "all"),
        // The CalDAV server's tasks (Jav-Caldav): the same as Tasks.org's on the phone.
        "tasks.createtask" to listOf("title", "due", "reminder", "notes", "priority", "list"), "tasks.viewtasks" to listOf("search", "done", "list"),
        "tasks.edittask" to listOf("task", "list", "title", "due", "reminder", "notes", "priority", "move_to"), "tasks.completetask" to listOf("task", "done", "list"),
        "tasks.deletetask" to listOf("task", "list"),
        "contacts.viewcontacts" to listOf("search", "list"),
        "contacts.createcontact" to listOf("name", "phone", "email", "organization", "notes", "birthday", "list"),
        "contacts.editcontact" to listOf("contact", "list", "name", "phone", "email", "add_phone", "remove_phone", "add_email", "remove_email", "organization", "notes", "birthday"),
        "contacts.deletecontact" to listOf("contact", "list"),
        "email.viewemails" to listOf("account", "search", "from", "since", "until", "unread", "folder"), "email.read" to listOf("email", "account"),
        "email.markallasread" to listOf("account"), "email.archive" to listOf("email", "account"), "email.delete" to listOf("email", "account"),
        "email.send" to listOf("to", "subject", "text", "from", "attach"), "email.reply" to listOf("email", "text", "account", "all", "attach"),
        "email.attachments" to listOf("email", "account"), "email.saveattachments" to listOf("email", "name", "to", "account"),
        "message.viewchats" to listOf("search", "account", "unread"), "message.readchat" to listOf("chat", "account"),
        "message.attachments" to listOf("chat", "account"), "message.saveattachments" to listOf("chat", "name", "to", "account"),
        "message.markallasread" to listOf("account"), "message.send" to listOf("chat", "text", "account"), "message.delete" to listOf("chat", "text", "account"),
        "knowledge.forget" to listOf("fact"),
        "launch.close" to listOf("name"),
        "window.close" to listOf("match"),
        "android-call.dial" to listOf("to"),
        "android-message.send" to listOf("to", "text"),
        "android-message.list" to listOf("from", "search", "minutes", "limit"),
        "filesystem.move" to listOf("from", "to"),
        "filesystem.create" to listOf("path", "text"),
        "filesystem.append" to listOf("path", "text"),
        "filesystem.download" to listOf("url", "to"),
        "web.search" to listOf("query"),
        "download.start" to listOf("url", "to"), "download.status" to listOf("id"), "download.cancel" to listOf("id"),
        "voice.record" to listOf("folder"), "voice.transcribe" to listOf("path", "to"), "voice.transcribestatus" to listOf("id"), "voice.transcribecancel" to listOf("id"),
        "desktops.switch" to listOf("to"),
        "screen.look" to listOf("device", "question"),
        "web.read" to listOf("url"),
        "math.calc" to listOf("expression"),
        "clipboard.share" to listOf("from"), "random.generate" to listOf("kind", "count", "length", "chars", "file"),
        "weather.get" to listOf("place"),
        "places.search" to listOf("query", "near", "open", "within"), "places.info" to listOf("name"),
        "osm.add" to listOf("name", "kind", "address", "hours", "phone", "website", "cuisine"),
        "filesystem.search" to listOf("query", "path"),
        "terminal.run" to listOf("command"),
        "process.end" to listOf("name"),
        "window.desktop" to listOf("match", "to"),
    )

    val enums: Map<String, Pair<String, List<String>>> = mapOf(
        "media.key" to ("key" to listOf("play", "pause", "play_pause", "next", "previous", "stop")),
        "media.shuffle" to ("on" to listOf("true", "false", "toggle")),
        "media.repeat" to ("mode" to listOf("off", "one", "all", "toggle")),
    )

    val args = mapOf(
        "info.get" to "-> battery, memory, storage, OS",
        "usage.get" to "-> how busy the device is right now: CPU, memory, GPU, network speed, temperatures, the busiest programs. For: CPU / RAM / GPU / network usage, why is it slow, what's using my CPU",
        "weather.get" to "place: a city, or empty for the owner's home -> now and the next 7 days. For: weather, forecast, will it rain, how cold is it",
        "places.search" to "query: what kind of place (pizza, pharmacy, coffee, gas station) or a place's name (La Paul, Polytechnic University of Timisoara), near: empty = near the owner, a town or address, or \"anywhere\" for a named place anywhere, open: true for only the ones open now, within: nearby (the owner said nearby / in the area: at most 5 km), nearest (the closest few, up to 30 km), a distance the owner named (\"100 km\", up to 200 km) or empty for a named place at any distance -> places from OpenStreetMap: kind, distance, address, open now or not (the app shows them on a map). For: what's nearby, pizza places near me, is X open, where is X, the address of X",
        "osm.add" to "name, kind (pizza restaurant, bakery, pharmacy…), address (street and number, town), hours: in OpenStreetMap's form, e.g. \"Mo-Fr 09:00-18:00; Sa 10:00-14:00; Su off\" (read a schedule photo with picture.look first), phone, website, cuisine -> the owner checks and edits it in a popup, then it is added to OpenStreetMap. For: add this place to OpenStreetMap / OSM, put it on the map",
        "places.info" to "name: a place from the last places.search, or any place's name -> its address, opening hours, open now, phone, email, website. For: tell me more about X, X's phone number, when does X close",
        "exchange.convert" to "amount: a number (1 for just the rate), from, to: currencies (EUR, USD, RON, euros, lei, dollars…) -> today's rate and the amount converted. For: exchange rate, how much is 50 euros in lei",
        "filesystem.search" to "query: words of the file's name or a pattern like *.pdf, path: where to look (empty = the home folder; a folder the owner names, e.g. ~/Documents) -> matching files, newest first. For: find / where is / search for a file",
        "terminal.run" to "command: one shell command line, exactly what the owner asked to run -> its output. Only when the owner asks to run a command / use the terminal; never sudo",
        "process.end" to "name: the program to end, every process of it (e.g. steam, waterfox). For: kill / terminate / force quit / end a program that's stuck; to just close it, window.close",
        "units.convert" to "value: the number, from: its unit, to: the unit wanted, e.g. 26.2, miles, km / 100, fahrenheit, celsius / 5, cups, ml -> the converted value. Length, weight, volume, temperature, speed, area, time, data, energy, pressure, power (not money)",
        "random.generate" to "kind: password, uuid, text, number, pin, name, first name, last name, city, country, place, language, color, word, coin or dice; count: how many (empty = 1); length: characters for password / text / pin, or a number's range (1-100); chars: for password / text, the kinds named, as words: lowercase, uppercase, numbers, symbols ('letters and numbers' = 'lowercase, uppercase, numbers'; 'uppercase and symbols' = 'uppercase, symbols'; empty = all four); file: a path to save them, one per line (e.g. ~/Documents/passwords.txt), empty = just tell them -> the values. Never make these up yourself",
        "math.calc" to "expression: the calculation, e.g. 17*23, (4+5)/3, sqrt(2), 15% * 80, 2^10, 5!, sin(30) (degrees) -> the exact result. Use it for every calculation; never work out numbers yourself",
        "notify.show" to "title?, text",
        "browser.open" to "url: a web page. Only when the owner wants to see it in their browser (open / show me / go to). To read a page or find something on it (a download link, a fact), use \"this Jav\" web.read",
        "launch.app" to "name: the app's name, e.g. WhatsApp, Kate, Spotify. Only to start an app the owner names; never to open a file or folder (that's launch.open)",
        "launch.open" to "path: a file or folder, its full path from an earlier result (~ = home, e.g. ~/Downloads) -> opens it the usual way: a picture in the picture viewer, a document in its app, a folder in the file manager. For: open this file / folder / picture / my Downloads, show it",
        "launch.list" to "query?",
        "clipboard.get" to "", "clipboard.set" to "text",
        "clipboard.share" to "from: the device whose clipboard is copied (\"\" = the one the owner is on; \"copy the phone's clipboard to the computer\" = the phone) -> copied to every other device, text or image. Use it when the owner asks to send / share / copy a clipboard to other devices",
        "media.key" to "key: play|pause|play_pause|next|previous|stop",
        "media.like" to "-> likes / loves / thumbs up what's playing (its app's own like button). For: like this song, add this to my liked songs",
        "media.shuffle" to "on: true|false|toggle -> shuffle in the app playing. For: shuffle, turn shuffle off",
        "media.repeat" to "mode: off|one (this song)|all|toggle -> repeat in the app playing. For: repeat this song, loop, turn off repeat",
        "media.info" to "-> what's playing: app, title, artist, playing/paused",
        "media.volume" to "one of: level 0-100 | change ±% (a bit = 10) | mute true|false|toggle",
        "torch.set" to "on",
        "process.run" to "command",
        "process.list" to "-> running programs with pids", "process.kill" to "pid: from process.list (to end a program by name: process.end)",
        "filesystem.list" to "path", "filesystem.read" to "path (a text file or a PDF: you get its text)", "filesystem.write" to "path, text: REPLACES the whole file with text (to add a line: filesystem.append; to change part of it: filesystem.read, then write it all back changed)",
        "filesystem.stat" to "path", "filesystem.mkdir" to "path", "filesystem.delete" to "path (or paths: a list, for several at once), recursive?: true to delete a folder with what's in it. Only when the owner asks to delete / remove those. The device may ask the owner first",
        "screenshot.take" to "", "screenshot.save" to "take a screenshot and save it -> the file's path",
        "filesystem.move" to "from, to: full paths (~ = home); to may be a folder. Use paths from filesystem.list, never invented ones",
        "filesystem.append" to "path: an existing text file (~ = home), text: what to add at its end, on a new line. For: add / append / write something to / put this in that file. A new file: filesystem.create",
        "filesystem.create" to "path: a new file, e.g. ~/Downloads/notes.txt (~ = home), text: what's in it. For: make / write / create a (text) file",
        "filesystem.download" to "url: a web link, or pictures (every picture of the last search) or picture:N (one of them), to: a folder, e.g. ~/Downloads. For: save / download those images, that page, this file",
        "web.search" to "query: search the web for facts you don't know or anything that changes (news, who won, prices, scores, recent events) -> titles, snippets, links. Your memory is out of date for these: search",
        "web.read" to "url: a link copied exactly from the search results (never a made-up address); read one page when the snippets aren't enough, at most once per question (news: answer from the snippets); if it fails, read another result or answer from the snippets. Also gives the page's pictures (\"pictures: N\"): save them with download.start url=pictures, no need to look for download links",
        "screen.look" to "device: whose screen (the one the owner is on unless they name another), question: what to find out -> what's on that screen now. For what's on my screen / read this / what does this error say / what am I looking at",
        "devices.capabilities" to "everything each device can do; check it before saying you can't do something",
        "input.text" to "text", "input.key" to "key e.g. ctrl+s", "input.tap" to "x, y",
        "window.list" to "-> every open window: app, title, minimized, desktop. For: what's open, close all my windows (list first, then window.close each app that's visible)", "window.focus" to "match",
        "window.desktop" to "match: the app or window (this = the active one), to: a desktop number (1 = first), its name, next or previous. For: move / send a window to another desktop",
        "window.minimize" to "match", "window.maximize" to "match", "window.geometry" to "match, x?, y?, width?, height?",
        "desktops.list" to "-> the virtual desktops and which one is shown",
        "desktops.switch" to "to: a desktop number (1 = first), its name, next or previous. For: switch / go to desktop N, next desktop",
        "lock.screen" to "", "sleep.now" to "For: put the computer to sleep / suspend it (not power off)", "poweroff.now" to "", "reboot.now" to "",
        "services.list" to "", "services.status" to "name", "services.control" to "name, op: start|stop|restart",
        "packages.install" to "package", "packages.remove" to "package", "packages.upgrade" to "",
        "contacts.viewlists" to "-> the contact lists (accounts), how many each has, where new contacts go",
        "contacts.viewcontacts" to "search: a name, number, email, company, place, or how the owner is related to them as said (my mom, my wife, my boss), empty = all; list: only if named, else empty -> everything on each card: phones and emails with labels, birthday and other dates, addresses, job, relations (mother: …), notes",
        "contacts.createcontact" to "name; phone, email (several with commas), organization, notes, birthday (YYYY-MM-DD): only if said; list: only if named, else empty (the default list)",
        "contacts.editcontact" to "contact: the name as said (or my mom, my boss…); list: only if named; then only what changes: name (rename), phone / email (replace all; none clears), add_phone, remove_phone, add_email, remove_email, organization, notes, birthday. Empty = unchanged",
        "contacts.deletecontact" to "contact: the name as said; list: only if named, else empty (deletes it everywhere)",
        "email.viewaccounts" to "EMAIL (mail, inbox), not chats -> the owner's email accounts and which is the default",
        "email.viewemails" to "EMAIL (mail, inbox), not chats or text messages. account: only if the owner names one (gmail, work…), else empty = every account; search: words in the subject or text; from: a sender's name or address; since, until: YYYY-MM-DD; unread: true for unread only; all only if said -> the newest emails first (from, subject, date, account, id)",
        "email.read" to "email: its id from email.viewemails, or words from its subject / sender; account: only if named -> the whole email, with how many files are attached (say the count; name them if there are few)",
        "email.markallasread" to "account: only if named, else empty = every account",
        "email.archive" to "email: its id or words from its subject / sender; account: only if named",
        "email.delete" to "email: its id or words from its subject / sender; account: only if named -> moved to the Trash. Only when the owner says delete / remove / trash",
        "email.send" to "to: an email address, a contact's name or a relation as said (my mom, my boss; looked up); subject; text: the message, written out; from: the account to send from, only if the owner names one (else the default); attach: files to attach, only if the owner asks (their names or paths, comma-separated; found on the device the owner is on), else empty",
        "email.reply" to "email: its id or words from its subject / sender; text: the reply, written out; all: true to reply to everyone; account: only if named; attach: files to attach, only if asked, else empty",
        "email.attachments" to "email: its id or words from its subject / sender; account: only if named -> its attached files (name, type, size). For: what's attached, what are the attachments",
        "email.saveattachments" to "email: its id or words from its subject / sender; name: one attachment's name, empty = all of them; to: a folder, empty = Downloads; account: only if named -> saves them on the device the owner is on. For: save the attachments / save all / save that file",
        "message.viewaccounts" to "CHATS (Matrix: chats, DMs, group chats), not email -> the owner's chat accounts and which is the default",
        "message.viewchats" to "CHATS (Matrix: chats, DMs, group chats), not email and not the phone's SMS; 'check my chats' = this. search: words in the chat's name, empty = all; account: only if named, else empty = every account; unread: true for unread only -> chats, latest message first",
        "message.readchat" to "chat: its name as said; account: only if named -> the latest messages",
        "message.attachments" to "chat: its name as said; account: only if named -> the files, pictures, videos and voice messages sent in it lately (name, kind, size, who, when)",
        "message.saveattachments" to "chat: its name as said; name: a file's name (words of it) or picture / video / audio, all = every recent one, empty = the newest; to: a folder, empty = Downloads; account: only if named -> saves them on the device the owner is on. For: save / download the file / picture they sent",
        "message.markallasread" to "account: only if named (all = every account), else empty = the default account",
        "message.delete" to "chat: the chat's name; text: words of the message (empty = the owner's newest one) -> the owner's own message removed for everyone. Only when the owner says delete / remove / unsend",
        "message.send" to "chat: the chat or person's name as said (ask the owner which chat if they didn't say); text: the message, written out; account: only if named",
        "tasks.viewlists" to "-> the task lists on the owner's CalDAV server, open tasks each, where new ones go",
        "tasks.createtask" to "Same as android.createtask, on the owner's CalDAV server",
        "tasks.viewtasks" to "Same as android.viewtasks, on the owner's CalDAV server",
        "tasks.edittask" to "Same as android.edittask (NOT for marking done: tasks.completetask)",
        "tasks.completetask" to "task: its title as said; done: false = not done again; list: only if named",
        "tasks.deletetask" to "task: its title as said; list: only if named, else empty",
        "calendar.viewevent" to "event: its title as said; calendar: only if named -> one event in full",
        "android.createtask" to "title; due (YYYY-MM-DD for a day, YYYY-MM-DDTHH:MM for a time; work it out from Now) only when the owner says due / by / deadline: it also reminds when due; reminder (YYYY-MM-DDTHH:MM) only when the owner says remind me; both if both are said; notes, priority (high, medium = normal, low), list (a list's name): only if said, else empty (the owner's default list)",
        "android.viewtasks" to "search: words in the task, empty = all; done: false = open ones (default), true = finished, all; list: only that list if the owner names one, else empty = every list -> the tasks (title, due, list, done) and how many are open / finished",
        "android.edittask" to "NOT for marking done / not done (that is android.completetask). task: its title as said; list: only if the owner names the list it's in, else empty = every list; then only what changes: title (rename), notes (the description), due (only for a due date / deadline; none clears it), reminder (only for remind me: YYYY-MM-DDTHH:MM, none removes it), priority, move_to (another list); empty = unchanged",
        "android.deletetask" to "task: its title as said; list: only if named, else empty (deletes it for good, its subtasks too)",
        "calendar.viewcalendars" to "-> the owner's calendars, which can take events, where new events go",
        "calendar.viewevents" to "from, to: YYYY-MM-DD (empty = today and the next 7 days; work dates out from Now); search: words in the event, else empty; calendar: only if named, else empty -> events with start, end, place, reminders",
        "calendar.createevent" to "title; start: YYYY-MM-DD for all day, YYYY-MM-DDTHH:MM for a time (from Now); end: only if said (default 1 hour / that day); location, notes: only if said; reminders: how long before, e.g. 10m, 1h, 1d (several with commas), only if said; calendar: only if named, else empty (the default one)",
        "calendar.editevent" to "event: its title as said; calendar: only if named; then only what changes: title, start, end, location, notes (none clears), move_to (another calendar); reminders: replace them all (none = remove all); add_reminders: more, e.g. 1h; remove_reminders: those, or all. Empty = unchanged",
        "calendar.deleteevent" to "event: its title as said; calendar: only if named, else empty",
        "alarm.viewalarms" to "-> the next alarm (any clock app) and the alarms you set, each with when it rings and in how long (say both); the clock's other alarms can't be read. For: what alarms do I have, when is my alarm, am I up early tomorrow",
        "alarm.createalarm" to "time: HH:MM, 24 h (\"7 am\" = 07:00; \"in 20 minutes\" = Now + 20 min); date: only if a day is said (today, tomorrow, monday, 3 january), else empty = the next time that hour comes; repeat: only if the owner says every … (every monday, weekdays, every day), else empty = rings once; never both date and repeat; label: only a name the owner gives it, never a day; vibrate: empty -> sets it in the clock app. For: set an alarm, wake me up at, alarm for",
        "alarm.editalarm" to "time: the alarm's current time (HH:MM) or empty; label: its label if that's how it was named; newTime, newDate (a day: tomorrow, friday, 3 january), newLabel, repeat (every …; \"once\" = no longer repeats): only what changes, else empty -> the old one deleted, the new one set. For: move my alarm to, change the alarm",
        "alarm.deletealarm" to "time: HH:MM of the alarm, or label: its name, or all: true for every alarm (only if said) -> deleted in the clock app. For: delete / remove / cancel my alarm, turn off the 7 o'clock alarm",
        "download.start" to "url: the file's own address (from web.read's \"Download links\", never a web page or a made-up link), or pictures / picture:N (the last search's pictures); to: a folder, only if the owner names one (else empty: Downloads). Starts it in the background -> done, or its progress (size, speed): then say it's downloading; you'll be told when it ends",
        "download.status" to "id: empty for all -> each download's progress",
        "voice.record" to "folder: only if the owner names one (else empty: the Voice Notes folder). Starts recording a voice note on that device (one at a time) -> its file. For: start recording, record a voice note / memo (on the device the owner is on unless another is named)",
        "voice.stop" to "Stops the voice note being recorded and saves it -> its file and length. For: stop recording, that's it, done recording",
        "voice.discard" to "Deletes the voice note being recorded, else the last one saved. For: discard / delete / throw away the recording / voice note",
        "voice.status" to "-> recording or not (and for how long), the last note, transcriptions. For: am I recording, is it still recording",
        "voice.transcribe" to "path: the audio file (empty = the last voice note); to: a folder, only if the owner names one (else beside the file). Writes a .txt with [mm:ss] timestamps in the background -> its progress: say it's transcribing; you'll be told when it ends. For: transcribe the note / this recording / an audio file",
        "voice.transcribestatus" to "id: empty for all -> each transcription's progress",
        "voice.transcribecancel" to "id: empty = the one running",
        "download.cancel" to "id: empty = the one running",
        "picture.look" to "path: a picture file's full path (from an earlier result, on the device the owner is on), a picture's web link, or picture:N for the last search's pictures; question: what the owner wants to know about it -> what you see in it. For: analyse / describe / look at this picture, photo, image, what's in it. A PDF here gives its text",
                "jobs.list" to "-> what's downloading or running in the background, with its progress (how's the download going?)",
        "notifications.check" to "-> what came in since the last check (new emails, chat messages…), newest last; then tell the owner briefly, grouped (who wrote, about what). For: check my notifications, give me a recap / summary, what did I miss, anything new",
        "android.viewlists" to "-> the owner's task lists: name, open tasks, which one new tasks go to",
        "android.completetask" to "THE action to mark a task done / completed / finished, or not done again. task: its title as said; done: true = done, false = not done; list: only if named, else empty",
        "android-call.dial" to "to: the contact's name as said (e.g. Alex), a relation (my mom, my wife) or a number; looked up in the contacts",
        "android-call.end" to "",
        "android-message.send" to "to: contact name, a relation (my mom) or number, text",
        "android-message.list" to "the phone's SMS inbox, newest first. from: a contact name or number, empty = anyone; search: words in the text, empty = any; minutes: only that recent (e.g. 30), 0 = any time; limit: how many (default 10) -> each message's sender, text, when (\"3 min ago\") and any one-time code in it (code). For: read my texts / SMS, the 2FA / verification / login code I just got",
        "launch.close" to "name: the app to close",
        "knowledge.remember" to "fact: one short sentence about the owner, third person",
        "time.in" to "place: a city, country, US state or zone (Tokyo, Brazil, PST, UTC+3) -> the time and day there and how far ahead or behind the owner it is. For: what time is it in, the time difference with",
        "timer.settimer" to "length: like 10 minutes, 1h30m, 45s; label: only a name the owner gives it -> a timer on that device (the phone: in its clock app). For: set a timer, start a 5 minute timer, timer for",
        "timer.viewtimers" to "-> the timers Jav set and how long is left on each. For: how long is left on my timer, check my timers",
        "timer.stoptimer" to "label: which one (by its name), or all: true; neither = the next / ringing one -> stopped (the phone stops a ringing timer; a running one opens its clock app to cancel). For: stop / cancel the timer",
        "stopwatch.start" to "-> a stopwatch from zero on that device. For: start a stopwatch, time this",
        "stopwatch.stop" to "-> stops it and gives the time (kept, resume goes on). For: stop the stopwatch",
        "stopwatch.status" to "-> the time so far, running or not, laps. For: how long has the stopwatch been running",
        "stopwatch.lap" to "-> a lap time while it runs",
        "stopwatch.resume" to "-> goes on from where it stopped",
        "stopwatch.reset" to "-> back to zero, stopped",
        "time.wait" to "seconds: how long, e.g. 30 or 2 minutes (at most an hour). For: wait / pause / sleep for a while (between steps)",
        "time.wait_until" to "condition: what has to happen, in words (the song ended, the PC is idle); check: an action that reads it (media.info, window.list, usage.get…; empty = what's playing on each device); device: where to read it; every: seconds between checks (default 10); max: minutes to give up after (default 10) -> when it happened. For: wait until …",
        // Workflows (owner): named step-by-step routines on the workflows server.
        "workflows.list" to "-> the owner's workflows by name. For: what workflows do I have",
        "workflows.run" to "name: the workflow -> its steps; then do them in order, with your actions, one or more per step. For: run / start / do workflow X, do my X routine",
        "workflows.get" to "name -> its steps, to tell the owner (not to run them)",
        "workflows.create" to "name, steps: one step per line, in the owner's words (e.g. \"Pause the music\nLock the computer\"). For: make a NEW workflow (never for changing one that exists)",
        "workflows.import" to "path: the file (e.g. an exported .json; on the device the owner talks on), name: a new name (empty = the file's). For: import / load a workflow from a file",
        "workflows.set" to "name, steps: ALL of its steps, one per line, in order (replaces them). Only to rewrite most of a workflow; for one change use add_step / move_step / remove_step / change_step (they keep every other step exactly)",
        "workflows.add_step" to "name, step: in words, at: its position, 1 = first (empty = at the end). To add a step to a workflow; the others stay exactly as they are",
        "workflows.change_step" to "name, number: the step's number, step: the new words. To reword one step",
        "workflows.remove_step" to "name, number. To remove one step", "workflows.move_step" to "name, from, to: step numbers. To reorder",
        "workflows.rename" to "name, to: the new name. Only when the owner asks to rename it", "workflows.duplicate" to "name, to: the copy's name (empty = \"<name> copy\")",
        "workflows.delete" to "name: only when the owner asks to delete / remove that workflow",
        "workflows.schedule" to "name, when: in the owner's words (e.g. 'every weekday at 8 am', 'every 15 minutes', 'mondays at 6 pm'), 'when you start' (the device turns on / Jav opens), 'when I come back' (after a while away), or 'off' / 'on' / 'never' -> the schedule in words. For: run X automatically / every day at … / stop running X by itself. It runs only on the Javs set with workflows.devices",
        "workflows.enable" to "name: the workflow; enabled: false = switched off (hidden from you, never runs by itself), true = on again. Only when the owner says switch off / disable / turn on",
        "workflows.devices" to "name, devices: the Javs that run it (by hand or on its schedule), names with commas ('this Jav' = you; empty = any). For: run X only on the PC / on this phone",
        "workflows.export" to "name, path: where to save it, e.g. ~/Downloads/morning.json (empty = Downloads) -> the saved file. For: export / save a workflow to a file",
        "ai.tell" to "text: a message for that Jav; it tells the owner there or acts on it",
        "app.settings" to "open this Jav's settings (the settings window / page)",
        "app.quiet" to "minutes: stop listening for a while when the owner gives a time (be quiet / shut up / don't listen for 5 minutes); number, default 2, up to 1440 (a day)",
        "app.unquiet" to "end your quiet timer early (listen for the wake word again); only when the owner asks you to stop being quiet",
        "app.mute" to "mute yourself / stop listening, with no time given: the wake word stays off until the owner turns it back on. Never for pause / stop / play: those are media.key",
        "app.quit" to "close / quit / exit / shut down Javy itself (this assistant app) when the owner tells you to; never for closing other apps",
        "conversation.reset" to "reset / start over / forget or clear this conversation, chat or context (long-term knowledge stays)",
        "knowledge.forget" to "fact: a stored fact the owner explicitly asked to delete (never for 'clear the chat')",
        "window.close" to "match: the app or window to close",
        "android-install.uninstall" to "package",
    )
    /** Too heavy or useless for a voice assistant to pick by itself. */
    /**
     * Never offered to the model. Big outputs (read, list, screenshot), and anything that runs arbitrary or
     * destructive commands from a possibly misheard sentence (the 4B improvised `process.run "dial …"` when
     * calls were off). Those stay available to clients that call the proxy directly.
     */
    /** Actions that only read something: their result has to be told to the owner (another step reads it). */
    val reads = setOf(
        "info.get", "media.info", "contacts.viewcontacts", "contacts.viewlists", "android.viewtasks", "android.viewlists", "download.status", "voice.status", "voice.transcribestatus", "jobs.list", "notifications.check", "picture.look", "calendar.viewcalendars", "calendar.viewevents", "calendar.viewevent",
        "tasks.viewtasks", "tasks.viewlists", "email.viewaccounts", "email.viewemails", "email.read", "email.attachments", "message.viewaccounts", "message.viewchats", "message.readchat", "message.attachments", "android-message.list", "clipboard.get",
        "filesystem.list", "filesystem.stat", "process.list", "window.list", "desktops.list", "launch.list", "knowledge.list",
        "services.list", "services.status", "devices.capabilities", "screenshot.save", "web.search", "web.read", "screen.look",
        "usage.get", "math.calc", "random.generate", "units.convert", "weather.get", "exchange.convert", "filesystem.search", "terminal.run",
        "filesystem.read", "ai.ask", "ai.info", "workflows.list", "workflows.get", "workflows.run",
    )

    /**
     * Never offered to the model (owner: "stop hiding so much stuff from the brain", "make the rest of the actions visible":
     * each device decides with Disable / Ask / Enable, and a disabled action isn't announced at all). Only plumbing that
     * isn't for asking (screenshot.take's raw image: screenshot.save / screen.look; the knowledge file itself, already in
     * the prompt; ai.complete, the model offload). Everything that only reads is visible.
     */
    val hidden = setOf(
        "screenshot.take",
        "knowledge.get", "knowledge.list", "knowledge.set", "ai.complete", "ai.quiet", "ai.unquiet",
        // They wait for the whole file (owner: Jav waited on a 2.6 GB ISO): download.start instead.
        "filesystem.download", "download.download",
    )

    fun describe(action: String) = action + "(" + (args[action] ?: "") + ")"

    /**
     * Shorter hints for a small context window (the phone's 8k: with every module linked the full list alone was
     * ~10k tokens and the model failed with "prefix decode failed"). 1 = without the "For: …" phrases,
     * 2 = the arguments only (no "-> result"), 3 = the name only.
     */
    fun describe(action: String, detail: Int): String {
        val h = args[action] ?: ""
        return when {
            detail <= 0 -> describe(action)
            detail >= 3 || h.isBlank() -> action
            else -> {
                var t = h.substringBefore(" For:").trimEnd('.', ' ')
                if (detail >= 2) t = t.substringBefore("->").trimEnd(',', ' ')
                "$action($t)"
            }
        }
    }
}
