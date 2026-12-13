package com.hazia.amicorum.lock

import android.app.Activity

class MemoryAppLockStore(override var on: Boolean = false) : AppLockStore

/** Stands in for Android's fingerprint prompt: counts each ask and answers with [answer]. */
class FakeAuthenticator(var available: Boolean = true, var answer: Boolean? = true) : Authenticator {
    var asked = 0
    /** The last ask's callback, for an answer given later (when [answer] is null). */
    var pending: ((Boolean) -> Unit)? = null

    override fun available() = available

    override fun authenticate(activity: Activity, done: (Boolean) -> Unit) {
        asked++
        val a = answer
        if (a == null) pending = done else done(a)
    }
}
