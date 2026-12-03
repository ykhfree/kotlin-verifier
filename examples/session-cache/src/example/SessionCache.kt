package example

import java.util.concurrent.ConcurrentHashMap

class Session(val user: String)

/** Keeps one Session per user. Many threads can call getOrCreate at the same time. */
class SessionCache {
    private val sessions = ConcurrentHashMap<String, Session>()

    fun getOrCreate(user: String): Session =
        sessions.computeIfAbsent(user) { create(user) }

    private fun create(user: String): Session {
        require(user.isNotEmpty()) { "empty user" }
        return Session(user)
    }
}
