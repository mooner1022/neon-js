package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Elements of arrays and typed arrays read and written in place by the optimizing tier (JsIr.ELEM_OBJ...). */
class ElementAccessTest {
    private fun context(mode: ExecutionMode, threshold: Int): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx
    }

    /** The graph of function [name] of [src], built from the profile of evaluating [warm] in the interpreter. */
    private fun graph(src: String, name: String, warm: String): String = context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval(src)
        ctx.eval(warm)
        IrPrinter.print(IrBuilder((ctx.eval(name).raw as JSClosure).code, ints = true, elems = true).build())
    }

    /** The lines of [ir]'s blocks between the first loop header and the end. */
    private fun loop(ir: String) = ir.substring(ir.indexOf(" loop"))

    @Test
    fun theArrayIsCheckedOnceBeforeTheLoop() {
        val ir = graph("function sum(a, n) { var t = 0; for (var i = 0; i < n; i++) t += a[i]; return t }", "sum", "sum(new Float64Array(9), 9)")
        assertTrue("ElemLoad" in loop(ir), ir)
        assertTrue("ElemObj" in ir && "ElemObj" !in loop(ir) && "ElemData" !in loop(ir), ir)
        val dense = graph("function sum(a, n) { var t = 0; for (var i = 0; i < n; i++) t += a[i]; return t }", "sum", "sum([1, 2, 3], 3)")
        // (numbers, in boxes or not: a double either way)
        assertTrue("ElemLoad ${ElemForm.EITHER}.1" in loop(dense) && "ElemData" !in loop(dense) && "CheckNumber" !in loop(dense), dense)
    }

    @Test
    fun aCallInTheLoopKeepsTheBufferReadInIt() {
        // (the call may detach the buffer)
        val ir = graph("function f(a, g) { var t = 0; for (var i = 0; i < 9; i++) { g(); t += a[i] } return t }", "f",
            "f(new Int32Array(9), Date)")
        assertTrue("ElemData" in loop(ir) && "ElemObj" !in loop(ir), ir)
    }

    @Test
    fun typedLengthIsReadInPlace() {
        val ir = graph("function sum(a) { var t = 0; for (var i = 0; i < a.length; i++) t += a[i]; return t }", "sum", "sum(new Float64Array(9)); sum(new Float64Array(9))")
        assertTrue("TypedLength" in ir && "TypedLength" !in loop(ir), ir)
    }

    @Test
    fun formsTheProfileSaw() = context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        fun form(arg: String): Int {
            val cb: CodeBlock = (ctx.eval("var f = function (a, i) { return a[i] }; for (var x of $arg) f(x[0], x[1]); f").raw as JSClosure).code
            var pc = 0
            while (cb.code[pc] != Op.GET_ELEM) pc += Op.length(cb.code, pc)
            return cb.profile!!.elems!![pc].toInt() and 0xFF
        }
        assertEquals(ElemForm.FLOAT64 or ElemForm.NATIVE, form("[[new Float64Array(2), 1]]"))
        assertEquals(ElemForm.FLOAT64, form("[[new Float64Array(new ArrayBuffer(16)), 1]]"))
        assertEquals(ElemForm.UINT8, form("[[new Uint8Array(2), 1]]"))
        assertEquals(ElemForm.BIGINT64 or ElemForm.NATIVE, form("[[new BigInt64Array(2), 1]]"))
        assertEquals(ElemForm.BIGUINT64, form("[[new BigUint64Array(new ArrayBuffer(16)), 1]]"))
        assertEquals(ElemForm.INT16 or ElemForm.NATIVE or ElemForm.PART, form("[[new Int16Array(4).subarray(1), 1], [new Int16Array(4), 1]]"))
        assertEquals(ElemForm.ARRAY, form("[[[1, 2], 1], [['x'], 0]]"))
        assertEquals(ElemForm.STRING, form("[['xy', 1], ['x', 0]]"))
        // where there is no element: past the end, before the start, a hole
        assertEquals(ElemForm.ARRAY or ElemForm.OPEN, form("[[[1], 1]]"))
        assertEquals(ElemForm.ARRAY or ElemForm.HOLES, form("[[[, 1], 1], [[, 1], 0]]"))
        assertEquals(ElemForm.ARRAY or ElemForm.HOLES or ElemForm.OPEN, form("[[[, 1], 0], [[1], -1], [[1], 0]]"))
        assertEquals(ElemForm.INT8 or ElemForm.OPEN, form("[[new Int8Array(1), 1], [new Int8Array(1), 0]]"))
        assertEquals(ElemForm.INT16 or ElemForm.NATIVE or ElemForm.PART or ElemForm.OPEN, form("[[new Int16Array(4), 9], [new Int16Array(4).subarray(1), 1]]"))
        assertEquals(ElemForm.STRING or ElemForm.OPEN, form("[['x', 1], ['x', 0]]"))
        for (other in listOf("[[[1], 1.5]]", "[[[1], 1], ['x', 1]]", "[[new Int8Array(1), 1], [new Uint8Array(1), 0]]", "[[Object.assign([1], { 9999999: 1 }), 1]]", "[['x', 0], [['x'], 0]]", "[[[1], 0], [new Int8Array(1), 0]]", "[[[1], 'length']]",
            "[[new Float16Array(1), 0]]", "[[new Int8Array(new SharedArrayBuffer(1)), 0]]",
            "[[new Int8Array(new ArrayBuffer(1, { maxByteLength: 2 })), 0]]")) assertEquals(ElemForm.NONE, form(other), other)
    }

    /** A store that has an array's elements unboxed takes them from no load of the same array that found them boxed. */
    @Test
    fun anArrayReadAndWrittenIsFoundInOneForm() {
        for ((body, arg) in listOf(
            "for (var i = 0; i < 4; i++) p.data[i] = (p.data[i] + i + p.n) % 26; return p.data.join()" to "{ data: [0, 0, 0, 0], n: k }",
            "for (var y = 0; y < 2; y++) for (var x = 0; x < 3; x++) p[y][x] = p[y][x] * 0.5 + k; return p[0].join() + p[1].join()" to "[[k, 1, 2], [3, 4, k]]",
            "last = p; for (var i = 0; i < 4; i++) last[i] = last[i] + k / 2; return last.join()" to "[k, 1, 2, 3]",
        )) context(ExecutionMode.ADAPTIVE, 6).use { ctx ->
            val src = "let last = null; function f(p, k) { $body } var r = ''; for (var k = 0; k < 60; k++) r += f($arg, k) + ';'; r"
            val got = ctx.eval(src).asString()
            assertEquals(context(ExecutionMode.INTERPRETER, 1).use { it.eval(src).asString() }, got)
            val code = (ctx.eval("f").raw as JSClosure).code
            assertTrue(code.compiled is dev.mooner.neonjs.jit.opt.T2Code, body)
            assertNull(code.t2Failed, "$body: ${code.t2Failed}")
        }
    }

    /** Loops over arrays of every kind, warmed up and then given others: detached, shrunk, frozen, out of range... */
    @Test
    fun asTheInterpreter() {
        for (shard in listOf(5, 41)) {
            val src = "var SHARDS = 80, SHARD = $shard;$SCRIPT"
            val expected = context(ExecutionMode.INTERPRETER, 1).use { it.eval(src).asString() }
            assertEquals(expected, context(ExecutionMode.ADAPTIVE, 6).use { it.eval(src).asString() })
            // (code the JVM refused would only have been slower)
            assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
        }
    }

    private companion object {
        const val SCRIPT = """
var T=[Int8Array,Uint8Array,Uint8ClampedArray,Int16Array,Uint16Array,Int32Array,Uint32Array,Float32Array,Float64Array];
var N=24, out=[], h=0;
function put(x){ x=String(x); for(var i=0;i<x.length;i++) h=(h*31+x.charCodeAt(i))|0; }
function show(a){ var s=[]; for(var i=0;i<a.length;i++) s.push(Object.is(a[i],-0)?'-0':i in a?String(a[i]):'hole'); return s.join() }
var vals=[0,-0,1,-1,3,127,128,255,256,-129,65535,65536,2147483647,2147483648,4294967295,-2147483649,0.5,1.5,2.5,-0.5,1e300,NaN,Infinity,-Infinity];
var makers={
  own:C=>new C(N), part:C=>new C(N+6).subarray(3,N+3), bytes:C=>new C(new ArrayBuffer(N*C.BYTES_PER_ELEMENT)),
  bpart:C=>new C(new ArrayBuffer((N+4)*8),8,N), taken:C=>{var a=new C(N); new DataView(a.buffer).setInt8(0,0); return a},
  resz:C=>new C(new ArrayBuffer(N*C.BYTES_PER_ELEMENT,{maxByteLength:400})),
};
var bodies={
  sum:"var t=0;for(var i=0;i<a.length;i++)t+=a[i];return t",
  fill:"for(var i=0;i<n;i++)a[i]=v+i;return a[n-1]",
  bits:"for(var i=0;i<n;i++)a[i]=(v+i)|0;return a[0]",
  comp:"for(var i=0;i<n;i++){a[i]+=v;a[i]*=2}return a[1]",
  incs:"var t=0;for(var i=0;i<n;i++){t+=a[i]++;t-=--a[i]}return t",
  xor:"var t=0;for(var i=0;i<n;i++)t=(t*31+a[i])^a[n-1-i];return t",
  swap:"for(var i=0,j=n-1;i<j;i++,j--){var t=a[i];a[i]=a[j];a[j]=t}return a[0]",
  copy:"for(var i=0;i<n;i++)b[i]=a[i];return b[n-1]",
  nest:"var t=0;for(var i=0;i<4;i++)for(var j=0;j<n/4;j++)t+=a[i*(n/4)+j]*b[j];return t",
  dbl:"var t=0;for(var i=0;i<n;i+=0.5)if(i%1===0)t+=a[i];return t",
  over:"for(var i=-2;i<n+2;i++)a[i]=v;return a[n-1]",
  call:"var t=0;for(var i=0;i<n;i++){g(a,i);t+=a[i]}return t",
  tern:"var t=0;for(var i=0;i<n;i++)t+=(a[i]>v?a[i]:b[i]);return t",
  tryc:"var t=0;for(var i=0;i<n;i++){try{t+=a[i];if(i==5)throw 1}catch(e){t+=a[i]}}return t",
  prod:"for(var i=0;i<n;i++)a[i]=b[i]*b[i]*65537;return a[n-1]",
};
var sink=0; function g(a,i){ if(i===3) sink++; }
var ev={
  none:(a)=>a, oob:(a)=>a, detach:a=>{ if(a.buffer&&!a.buffer.resizable) a.buffer.transfer(); return a}, shrink:a=>{ if(a.buffer&&a.buffer.resizable) a.buffer.resize(16); return a},
  bytes:a=>{ if(a.buffer) new Uint8Array(a.buffer)[1]=7; return a}, other:a=>[1,2.5,,'4',5], arr:a=>Array.from({length:N},(_,i)=>i*1.25), str:a=>'0123456789',
  frozen:a=>Object.freeze([1,2,3]), args:a=>{return (function(){return arguments})(4,5,6)}, i32:a=>new Int32Array([5,6,7]), f64:a=>new Float64Array([5.5,6.5,7.5]), big:a=>({length:3,0:1,1:2,2:3}),
};
function call(f,a,b,n,v){ try{ return f(a,b,n,v,g) }catch(e){ return e.name } }
var arrs={ dense:()=>Array.from({length:N},(_,i)=>i), dbls:()=>Array.from({length:N},(_,i)=>i+0.5), strs:()=>Array.from({length:N},(_,i)=>'s'+i), holes:()=>{var a=[];a[3]=1;a[N-1]=2;return a}, mixed:()=>Array.from({length:N},(_,i)=>i%3?i:null)};
var W=typeof WARM==='number'?WARM:60, cnt=0;
var kinds=[]; for (var C of T) for (var m in makers) kinds.push([C.name+'.'+m,((C,m)=>()=>makers[m](C))(C,m)]); for (var m in arrs) kinds.push([m,arrs[m]]);
for (var [name,mk] of kinds) for (var bn in bodies) {
  h=0;
  for (var en in ev) { if (++cnt%SHARDS!==SHARD) continue;
    var f=new Function('a','b','n','v','g',"'use strict';"+bodies[bn]+'//'+cnt);
    var a=mk(), b=mk(); for (var i=0;i<N;i++){ if(name==='holes'||name==='strs') continue; a[i]=vals[i%5]; b[i]=vals[(i+2)%5]; }
    for (var w=0;w<W;w++) put(call(f,a,b,N,w%3)); put(show(a));
    for (var q=0;q<vals.length;q++){ a[q%N]=vals[q]; }
    for (var w=0;w<3;w++) put(call(f,a,b,N,vals[(w*7+cnt)%vals.length]));  put(show(a));
    var c=ev[en](a), n2=en==='oob'?N+3:N;
    for (var w=0;w<4;w++) { put(call(f,c,b,n2,w)); put(call(f,b,c,n2,'2')); put(call(f,c,b,n2,undefined)) }
    if (typeof c==='object') put(show(c)); put(show(b));
    var a2=mk(); for (var w=0;w<5;w++) put(call(f,a2,b,N,{valueOf(){return 3}})); put(show(a2));
  }
  out.push(name+' '+bn+' '+h);
}
out.join('\n')
        """
    }
}
