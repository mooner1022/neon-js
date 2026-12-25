package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** Strings, Maps and Sets iterated without result objects ([dev.mooner.neonjs.vm.Iteration.stepValue]), and the results `next` makes. */
class IteratorStepTest {
    private fun eval(src: String): String = ExecutionMode.entries.map { mode ->
        NeonEngine.builder().executionMode(mode).console(null).build().newContext().use { it.eval(src).asString() }
    }.distinct().joinToString(" <> ")

    @Test
    fun strings() {
        assertEquals("a|\uD83D\uDE00|\uD83D|b|\uDE00", eval("var r = []; for (var c of 'a\\uD83D\\uDE00\\uD83Db\\uDE00') r.push(c); r.join('|')"))
        assertEquals("0||x,y", eval("[[...''].length, [...''].join(), [...('x' + 'y')].join()].join('|')"))
    }

    @Test
    fun mapsAndSetsSeeChanges() {
        assertEquals("1a 2b 4d 5e", eval("""
            var m = new Map([[1, 'a'], [2, 'b'], [3, 'c']]), r = [];
            for (var [k, v] of m) { r.push(k + v); if (k === 2) { m.delete(3); m.delete(1); m.set(4, 'd') } if (k === 4) m.set(5, 'e') }
            r.join(' ')"""))
        assertEquals("1,2,3,9|1,2,3,9|1:1,2:2,3:3,9:9", eval("""
            var s = new Set([1, 2, 3]), r = []; for (var x of s) { r.push(x); if (x === 3) s.add(9) }
            [r.join(), [...s.keys()].join(), [...s.entries()].map(e => e.join(':')).join()].join('|')"""))
        // an iterator at its end stays there
        assertEquals("1 done done", eval("""
            var s = new Set([1]), it = s.values(), r = []; for (var x of it) r.push(x); s.add(2);
            for (var x of it) r.push(x); r.push(it.next().done ? 'done' : 'more'); r.push(it.next().done ? 'done' : 'more'); r.join(' ')"""))
    }

    @Test
    fun anotherNextIsCalled() {
        assertEquals("A,B|2|1,1", eval("""
            var sp = Object.getPrototypeOf(''[Symbol.iterator]()), mp = Object.getPrototypeOf(new Map().values());
            var next = sp.next; sp.next = function () { var r = next.call(this); if (!r.done) r.value = r.value.toUpperCase(); return r };
            var a = [...'ab'].join(); sp.next = next;
            var it = new Set([1, 2])[Symbol.iterator](); var n = 0; it.next = function () { return n++ < 2 ? { value: 0, done: false } : { done: true } };
            var b = [...it].length;
            var own = new Map([[1, 1]]).entries();
            [a, b, [...own].join()].join('|')"""))
        // breaking out calls a `return` given to the iterators' prototype
        assertEquals("closed 1", eval("""
            var mp = Object.getPrototypeOf(new Map().values()), log = ''; mp.return = function () { log = 'closed'; return {} };
            for (var x of new Map([[1, 2]]).keys()) break; log + ' ' + x"""))
    }

    @Test
    fun results() {
        assertEquals("""{"value":1,"done":false}|value,done|true|{"done":true}|x""", eval("""
            var it = [1][Symbol.iterator](), a = it.next(), b = it.next(), d = Object.getOwnPropertyDescriptor(a, 'done');
            var s = JSON.stringify(a); a.x = 'x'; delete b.value;
            [s, Object.keys(it.next()).join(), d.writable && d.enumerable && d.configurable, JSON.stringify(b), a.x].join('|')"""))
        // Object.prototype with properties of its own: the results are ordinary objects of it still
        assertEquals("p|1|2", eval("Object.prototype.extra = 'p'; var r = new Set([1]).values().next(); Object.prototype.value2 = 2; [r.extra, r.value, new Set([1]).values().next().value2].join('|')"))
    }

    @Test
    fun stepsCountAgainstTheLimits() {
        // spread over a Set that grows while it is read has no back edge of the program's
        NeonEngine.builder().executionMode(ExecutionMode.INTERPRETER).sandbox(SandboxPolicy.builder().maxExecutionTime(300).build())
            .console(null).build().newContext().use { c ->
                assertThrows(NeonTimeoutException::class.java) {
                    c.eval("var s = new Set([0]); Array.from(s, x => { s.delete(x); s.add(x + 1); return 0 })")
                }
            }
    }
}
