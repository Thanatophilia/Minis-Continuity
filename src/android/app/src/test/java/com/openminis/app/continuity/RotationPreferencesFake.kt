// SPDX-License-Identifier: GPL-3.0-only
// Modified 2026-12-02.
package com.openminis.app.continuity

import android.content.SharedPreferences
import java.lang.reflect.Proxy

/** JVM-only proxy: Android interfaces are real; no stubbed Android method body is executed. */
internal class RotationPreferencesFake(diskSnapshot: Map<String, String> = emptyMap()) {
    val disk = LinkedHashMap(diskSnapshot)
    val memory = LinkedHashMap(diskSnapshot)
    var failCommit = false
    var throwCommit = false
    var commits = 0
    var beforeCommit: (() -> Unit)? = null

    val preferences: SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getString" -> memory[args!![0]] ?: args[1]
            "contains" -> memory.containsKey(args!![0])
            "getAll" -> memory.toMap()
            "edit" -> editor()
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args!![0]
            "toString" -> "RotationPreferencesFake"
            else -> error("Unexpected preferences operation ${method.name}")
        }
    } as SharedPreferences

    private fun editor(): SharedPreferences.Editor {
        val changes = linkedMapOf<String, String>()
        return Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString" -> { changes[args!![0] as String] = args[1] as String; proxy }
                "commit" -> {
                    beforeCommit?.invoke()
                    commits++
                    memory.putAll(changes) // Android cache may change even on failed disk commit
                    if (throwCommit) throw IllegalStateException("simulated disk exception")
                    if (!failCommit) disk.putAll(changes)
                    !failCommit
                }
                "apply" -> error("Repository must synchronously commit before returning")
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                else -> error("Unexpected editor operation ${method.name}")
            }
        } as SharedPreferences.Editor
    }

    fun restart() = RotationPreferencesFake(disk)
}
