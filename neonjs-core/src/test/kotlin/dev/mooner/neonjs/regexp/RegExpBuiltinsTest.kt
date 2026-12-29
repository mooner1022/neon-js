package dev.mooner.neonjs.regexp

import dev.mooner.neonjs.NeonEngine
import dev.mooner.neonjs.NeonException
import dev.mooner.neonjs.SandboxPolicy
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** RegExp's built-ins around a match: exec's results, replace, lastIndex and the legacy static properties. */
class RegExpBuiltinsTest {
    private fun eval(src: String): String = NeonEngine.builder().console(null).build().newContext().use { it.eval(src).asString() }

    @Test
    fun replacementTemplates() {
        // the expected strings are V8's
        val s = "ab-12 cd-34"
        for ((template, expected) in listOf(
            "" to " ", "x" to "x x", "$" to "$ $", "$$" to "$ $", "$$1" to "$1 $1", "$&" to "ab-12 cd-34", "[$1|$2]" to "[ab|12] [cd|34]",
            "$2$1" to "12ab 34cd", "$3" to "$3 $3", "$0" to "$0 $0", "$01$02" to "ab12 cd34", "$10" to "ab0 cd0", "$20" to "120 340", "$1$" to "ab$ cd$",
            "<$`>" to "<> <ab-12 >", "<$'>" to "< cd-34> <>", $$"$x$1" to $$"$xab $xcd", "$<a>" to "$<a> $<a>", "$" + "$" + "&" to "$& $&",
        )) assertEquals(expected, eval("'$s'.replace(/(\\w+)-(\\d+)/g, ${quote(template)})"), template)
        for ((template, expected) in listOf(
            "$<n>:$<w>" to "12:ab 34:cd", "$<nope>." to ". .", "$<n" to "$<n $<n", "$<w>$1$2" to "abab12 cdcd34", "a$<w>b$$" to "aabb$ acdb$",
        )) assertEquals(expected, eval("'$s'.replace(/(?<w>\\w+)-(?<n>\\d+)/g, ${quote(template)})"), template)
        assertEquals("[x][y]", eval("'ax by'.replace(/a(?<c>x) |b(?<c>y)/g, '[$<c>]')"))
        assertEquals("<undefined|b><a|undefined>", eval("'ba'.replace(/(a)|(b)/g, (m, a, b) => '<' + a + '|' + b + '>')"))
        assertEquals("[b:][:a]", eval("'ba'.replace(/(a)|(b)/g, '[$2:$1]')"))
        assertEquals("-a-b-", eval("'ab'.replace(/(?:)/g, '-')"))
        assertEquals("ab", eval("'ab'.replace(/x/g, '-')"))
    }

    private fun quote(s: String) = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

    @Test
    fun replacersRunAfterAllMatches() {
        assertEquals("1:0:3:c,1:1:3:c,1:2:3:c", eval("""
            var re = /[a-c]/g, seen = [];
            'abc'.replace(re, function (m, i) { seen.push(arguments.length - 2 + ':' + i + ':' + (re.lastIndex = 3) + ':' + RegExp.lastMatch); return m; });
            seen.join()"""))
        // the replacer may match the same expression, change it and throw
        assertEquals("<aX><bX!>|0", eval("""
            var re = /[a-c]/g;
            var r = 'ab'.replace(re, function (m) { return '<' + m + 'q'.replace(/q/, 'X') + (re.test('zzc') ? '' : '!') + '>'; });
            r + '|' + re.lastIndex"""))
        assertEquals("boom,b", eval("var re = /a|b/g; try { 'ab'.replace(re, () => { throw 'boom' }) } catch (e) { e + ',' + re.exec('ab', re.lastIndex = 1)[0] }"))
        assertEquals("a,0,ab,{\"x\":\"a\"}", eval("var o; 'ab'.replace(/(?<x>a)/, (...a) => { o = a; }); [o[1], o[2], o[3], JSON.stringify(o[4])].join()"))
    }

    @Test
    fun lastIndex() {
        assertEquals("1,2,0,1", eval("var re = /a/g, r = []; r.push((re.exec('aa'), re.lastIndex)); r.push((re.exec('aa'), re.lastIndex)); r.push((re.exec('aa'), re.lastIndex)); r.push((re.exec('aa'), re.lastIndex)); r.join()"))
        assertEquals("2|3|number", eval("var re = /a/g; re.lastIndex = '1'; re.exec('aaa'); var x = re.lastIndex; re.exec('aaa'); x + '|' + re.lastIndex + '|' + typeof re.lastIndex"))
        assertEquals("0,0", eval("var re = /a/g; re.lastIndex = 9; re.exec('a'); var x = re.lastIndex; re.lastIndex = -5; re.test('b'); x + ',' + re.lastIndex"))
        assertEquals("TypeError,0", eval("var re = Object.freeze(/a/g); try { re.exec('a') } catch (e) { e.name + ',' + re.lastIndex }"))
        assertEquals("null,TypeError", eval("var re = Object.freeze(/a/); String(re.exec('b')) + ',' + (() => { try { return Object.freeze(/a/y).exec('b') } catch (e) { return e.name } })()"))
        assertEquals("1,k", eval("var re = /a/g; re.k = 'k'; delete re.k; re.k = 'k'; re.exec('a'); re.lastIndex + ',' + re.k"))
        // (valueOf may do anything)
        assertEquals("b,2", eval("var re = /a/g; re.lastIndex = { valueOf() { re.compile('b', 'g'); return 1; } }; re.exec('ab')[0] + ',' + re.lastIndex"))
    }

    /** A match that ends before the lastIndex it was looked for from: in the middle of a pair, which it starts at. */
    @Test
    fun emptyMatchesFromTheMiddleOfAPair() {
        val s = "'a\\uD83D\\uDE00b'"
        for (re in listOf("/x*/gu", "/(?=.)/gu", "/x*/uy", "/$|(?:)/gu", "/(?:)/gv"))
            assertEquals("1,0,1", eval("var re = $re; re.lastIndex = 2; var m = re.exec($s); [m.index, m[0].length, re.lastIndex].join()"), re)
        assertEquals("true,1", eval("var re = /x*/gu; re.lastIndex = 2; re.test($s) + ',' + re.lastIndex"))
    }

    @Test
    fun legacyStatics() {
        assertEquals("b|c||c|a|d", eval("/(b)(c)/.exec('abcd'); [RegExp.$1, RegExp.$2, RegExp.$3, RegExp.lastParen, RegExp.leftContext, RegExp.rightContext].join('|')"))
        assertEquals("x|||", eval("/(b)(c)/.exec('abcd'); /(x)/.exec('x'); [RegExp.$1, RegExp.$2, RegExp.$3, RegExp.$9].join('|')"))
        assertEquals("j|i|y", eval("/(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)/.exec('abcdefghijk'); [RegExp.lastParen, RegExp.$9, 'xyx'.replace(/(x)|(y)/g, '') + RegExp.$2 + (RegExp.$1 && 'y')].join('|')"))
        assertEquals("|y", eval("'xy'.replace(/(x)|(y)/g, 'z'); RegExp.$1 + '|' + RegExp.$2"))
    }

    @Test
    fun limitsHold() {
        fun engine(b: SandboxPolicy.Builder) = NeonEngine.builder().sandbox(b.build()).console(null).build().newContext()
        engine(SandboxPolicy.builder().maxStringLength(100_000)).use {
            assertEquals("RangeError", it.eval("try { 'a'.repeat(1000).replace(/a/g, 'b'.repeat(101)).length } catch (e) { e.name }").asString())
            assertEquals(100_000, it.eval("'a'.repeat(1000).replace(/a/g, 'b'.repeat(100)).length").asInt())
            assertEquals("RangeError", it.eval("try { 'a'.repeat(1000).replace(/a/g, () => 'b'.repeat(101)).length } catch (e) { e.name }").asString())
        }
        engine(SandboxPolicy.builder().maxAllocatedBytes(64L shl 20)).use {
            assertThrows(NeonException::class.java) { it.eval("'a'.repeat(1 << 16).replace(/a/g, \"$'$`\").length") }
        }
    }
}
