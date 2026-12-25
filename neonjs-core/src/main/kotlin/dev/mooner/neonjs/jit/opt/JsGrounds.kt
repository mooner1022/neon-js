package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.runtime.GlobalIC
import dev.mooner.neonjs.runtime.GlobalSite
import dev.mooner.neonjs.runtime.InstanceStart
import dev.mooner.neonjs.runtime.PropIC
import dev.mooner.neonjs.runtime.PropSite

/**
 * The entries a property site's cache held ([entry] and those it links), or two sites' an instruction reads one after the
 * other ([and]). A prototype of another shape gives an object's shape another entry in place of the one it had
 * (PropCache.install). A receiver of another shape gives the site one more: where it had one, that may be the same object
 * with a property more (a function added to a namespace, a static to a class), so the new one is tried alone, once; where
 * both come, it fails too. Past two shapes nothing says that there will be one.
 */
internal class PropGrounds(private val site: PropSite, private val entry: PropIC, private val and: PropGrounds? = null) : Grounds() {
    override fun now(): Grounds? {
        val e = site.entry ?: return null
        val n = entries(e)
        val had = entries(entry)
        val on = if (n <= had) e else if (had == 1 && n == 2) e.withLink(null) else return null
        return PropGrounds(site, on, if (and == null) null else and.now() as PropGrounds? ?: return null)
    }

    override fun same(other: Grounds): Boolean {
        if (other !is PropGrounds || other.site !== site || entries(other.entry) != entries(entry)) return false
        var e: PropIC? = entry
        while (e != null) {
            var o: PropIC? = other.entry
            while (o != null && !alike(e, o)) o = o.link
            if (o == null) return false
            e = e.link
        }
        return if (and == null) other.and == null else other.and != null && and.same(other.and)
    }

    private fun entries(e: PropIC): Int = generateSequence(e) { it.link }.count()

    private fun alike(a: PropIC, b: PropIC): Boolean = a.shape === b.shape && a.slot == b.slot && a.kind == b.kind && a.next === b.next &&
        (a.chain === b.chain || a.chain != null && b.chain != null && a.chain.size == b.chain.size && a.chain.indices.all { a.chain[it] === b.chain[it] })
}

/** Where a global variable's site found it: a script that declares another gives the global object another shape. */
internal class GlobalGrounds(private val site: GlobalSite, private val cache: GlobalIC) : Grounds() {
    override fun now(): Grounds? = site.cache?.let { GlobalGrounds(site, it) }
    override fun same(other: Grounds): Boolean = other is GlobalGrounds && other.site === site && other.cache.let {
        it === cache || it.token === cache.token && it.index == cache.index && it.shape === cache.shape && it.slot == cache.slot && it.epoch == cache.epoch
    }
}

/** What a constructor's instances start as (CodeBlock.instances): a static property added to a class gives the class another shape. */
internal class InstanceGrounds(private val maker: CodeBlock, private val from: InstanceStart) : Grounds() {
    override fun now(): Grounds? = maker.instances?.takeIf { it.root != null }?.let { InstanceGrounds(maker, it) }
    override fun same(other: Grounds): Boolean = other is InstanceGrounds && other.maker === maker && other.from.let {
        it === from || it.shape === from.shape && it.slot == from.slot && it.root === from.root && it.roots === from.roots
    }
}
