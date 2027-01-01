package exoticatechnologies.util.reflect

import patchlib.api.context.Context
import patchlib.api.query.FieldQuery
import patchlib.api.query.MethodQuery

/**
 * Member access on the game's obfuscated classes, performed by PatchLib.
 *
 * PatchLib only hands out a [Context] to patch handlers, so [attach] keeps the first one our patches receive; every
 * lookup below then queries an arbitrary instance through it. Until a patch has run, lookups return null.
 */
object PatchReflection {
    @Volatile
    private var context: Context? = null

    fun attach(newContext: Context) {
        if (context == null) context = newContext
    }

    /** Calls [name] on [instance], matched by name and argument count. */
    fun invoke(name: String, instance: Any, vararg args: Any?): Any? {
        val context = context ?: return null
        val query = MethodQuery.create().methodName(name).parameterCount(args.size).build()
        val method = runCatching { context.getMethod(query, instance) }.getOrNull() ?: return null
        return runCatching { method.call<Any?>(*args) }.getOrNull()
    }

    fun field(name: String, instance: Any): Any? {
        val context = context ?: return null
        return runCatching {
            context.getField<Any>(FieldQuery.create().fieldName(name).build(), instance)?.get()
        }.getOrNull()
    }
}
