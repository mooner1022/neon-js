package dev.mooner.neonjs.vm

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.TemplateSite
import java.lang.ref.SoftReference

/**
 * The code of the texts last given to the `Function` constructors and to indirect `eval` in a realm: the same text again is
 * neither parsed nor compiled, and its functions, one code block's, get compiled once they are called often enough between
 * them. All that such code sees besides the text is the realm. The code is kept from a text's second time on, softly, that
 * of [ENTRIES] texts at most.
 */
internal class CodeCache {
    /** [kind]: the constructor's (Evaluator.createDynamicFunction), "eval"; parameters apart from the [body], each being well-formed alone. */
    data class Key(val kind: String, val params: String, val body: String)

    private val map = object : LinkedHashMap<Key, SoftReference<CodeBlock>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, SoftReference<CodeBlock>>) = size > ENTRIES
    }

    /** The hashes of texts seen once, each at its place. */
    private val seen = IntArray(SEEN)

    /** The code of [key], made by [compile] where it is not here. */
    fun get(key: Key, compile: () -> CodeBlock): CodeBlock {
        map[key]?.get()?.let { return it }
        val cb = compile()
        val h = key.hashCode()
        val at = h and SEEN - 1
        if (seen[at] != h) seen[at] = h
        else if (key.params.length + key.body.length <= MAX_TEXT && !hasTemplates(cb)) map[key] = SoftReference(cb)
        return cb
    }

    /** Whether [cb] or a function in it has a tagged template: each evaluation of the text is a place of its own, with its own template object. */
    private fun hasTemplates(cb: CodeBlock): Boolean = cb.constants.any { it is TemplateSite || it is CodeBlock && hasTemplates(it) }

    private companion object {
        const val ENTRIES = 64
        const val MAX_TEXT = 8192
        /** (A power of two.) */
        const val SEEN = 256
    }
}
