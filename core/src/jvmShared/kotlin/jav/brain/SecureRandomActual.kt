package jav.brain

import kotlin.random.asKotlinRandom

/** Passwords and UUIDs come from the OS's secure random source. */
internal actual fun secureRandom(): kotlin.random.Random = java.security.SecureRandom().asKotlinRandom()
