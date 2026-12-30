package dev.mooner.neonjs

import dev.mooner.neonjs.builtins.JSTypedArray
import dev.mooner.neonjs.compiler.ElemForm
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Buffers that hold their elements as such until their bytes are needed (JSArrayBuffer.store). */
class TypedArrayStoreTest {
    private fun <T> run(body: (NeonContext) -> T): T =
        NeonEngine.builder().console(null).build().use { e -> e.newContext().use(body) }

    /** Every method of every type gives the same on an array whose buffer holds elements as on one over bytes. */
    @Test
    fun elementsAndBytesBehaveAlike() = run { ctx ->
        assertEquals("ok", ctx.eval(SCRIPT).toString())
    }

    @Test
    fun bytesOnceTaken() = run { ctx ->
        fun store(src: String) = (ctx.eval(src).raw as JSTypedArray).buffer.store
        assertTrue(store("var f = new Float64Array(4); f[1] = 1.5; f.fill(2, 2); f.set([1], 0); f.reverse(); f") is DoubleArray)
        assertTrue(store("new Float32Array([1, 2]).slice(1)") is FloatArray)
        assertTrue(store("new Uint32Array(f)") is IntArray)
        assertTrue(store("new Int16Array(3)") is ShortArray)
        assertTrue(store("new Uint8Array(3)") is ByteArray)
        assertTrue(store("new Float64Array(new ArrayBuffer(16))") is ByteArray)
        assertTrue(store("f.subarray(1)") is DoubleArray, "a view of the same type reads the elements")
        assertTrue(store("new Uint8Array(f.buffer)[0]; f") is ByteArray, "a view of another type takes the bytes")
        assertEquals("2,2,1.5,1", ctx.eval("String(f)").toString())
    }

    /** What an element access notes of a view of another type is what the buffer holds from that access on, not before it. */
    @Test
    fun formsOfViews() = run { ctx ->
        val types = listOf("Int8", "Uint8", "Uint8Clamped", "Int16", "Uint16", "Int32", "Uint32", "Float32", "Float64", "BigInt64", "BigUint64")
        for (made in types) for (viewed in types) for (part in listOf("", ", 8", ", 0, 1")) for (load in listOf(true, false)) {
            val what = "${viewed}Array of a ${made}Array's buffer$part, load=$load"
            val view = ctx.eval("var v = new ${viewed}Array(new ${made}Array(16).buffer$part); v").raw as JSTypedArray
            val before = ElemForm.of(view, 0.0, load)
            ctx.eval(if (load) "v[0]" else "v[0] = ${if ("Big" in viewed) "1n" else "1"}")
            assertEquals(ElemForm.of(view, 0.0, load), before, what)
            assertNotEquals(ElemForm.NONE, before, what)
        }
    }

    private companion object {
        const val SCRIPT = """
var T=[Int8Array,Uint8Array,Uint8ClampedArray,Int16Array,Uint16Array,Int32Array,Uint32Array,Float16Array,Float32Array,Float64Array,BigInt64Array,BigUint64Array];
var vals=[0,-0,1,-1,127,128,255,256,-129,65535,65536,2147483647,2147483648,4294967295,4294967296.5,-2147483649,0.5,1.5,2.5,-0.5,1e-8,1e300,NaN,Infinity,-Infinity,3.4e38];
var log=[];
function dump(a){return Array.prototype.map.call(a,x=>Object.is(x,-0)?'-0':String(x)).join()}
for (var C of T){ var big=C===BigInt64Array||C===BigUint64Array; var v=big?vals.filter(Number.isFinite).map(x=>BigInt(Math.trunc(x))):vals;
  var a=new C(v); var b=new C(new ArrayBuffer(v.length*C.BYTES_PER_ELEMENT)); new Uint8Array(b.buffer); new DataView(b.buffer).getInt8(0);
  for (var i=0;i<v.length;i++) b[i]=v[i];
  function same(tag){var x=dump(a),y=dump(b); if(x!==y) log.push(C.name+' '+tag+'\n '+x+'\n '+y)}
  same('ctor');
  for (var f of [z=>z.reverse(),z=>z.copyWithin(3,1,9),z=>z.copyWithin(1,3,9),z=>z.fill(v[5],2,6),z=>z.subarray(4,10).fill(v[2],1,3),z=>z.subarray(3).reverse(),
     z=>z.set(z.subarray(0,5),2),z=>z.set([v[1],v[2]],4),z=>z.sort(),z=>z.subarray(2,8).sort((p,q)=>p<q?1:p>q?-1:0),z=>{z.set(z.slice(2,7),1)},z=>{z.set(new C(z.subarray(5,9)),0)},
     z=>{z[-1]=v[0];z[1000]=v[0];z[1.5]=v[0];z['2']=v[3]}, z=>{z.set(z.toReversed())}, z=>{z.set(z.with(1,v[4]))}]) {f(a);f(b);same(String(f))}
  for (var D of T){ var bd=D===BigInt64Array||D===BigUint64Array; if(bd!==big) continue; var p=dump(new D(a)),q=dump(new D(b)); if(p!==q) log.push('conv '+C.name+'->'+D.name);
     var t1=new D(40),t2=new D(new ArrayBuffer(40*D.BYTES_PER_ELEMENT)); new Uint8Array(t2.buffer); t1.set(a,3); t2.set(b,3); if(dump(t1)!==dump(t2)) log.push('set '+C.name+'->'+D.name); }
  var ua=new Uint8Array(a.buffer), ub=new Uint8Array(b.buffer); if(C.name.indexOf('Float')<0&&dump(ua)!==dump(ub)) log.push('bytes '+C.name+dump(ua)+'\n'+dump(ub));
  same('after bytes'); ua[3]=77; ub[3]=77; same('byte write'); a[1]=v[7]; b[1]=v[7]; same('write after'); if(dump(ua)!==dump(ub)&&C.name.indexOf('Float')<0) log.push('bytes2 '+C.name);
  var n=new C(8); n[0]=v[2]; var tr=n.buffer.transfer(); if(n.length!==0||n[0]!==undefined) log.push('detach'); if(String(new C(tr)[0])!==String(new C([v[2]])[0])) log.push('transfer '+C.name);
  n[0]=v[2]; try{n.fill(v[2]);log.push('no throw')}catch(e){}
  var m=new C(4); m[2]=v[2]; var other=new (big?BigUint64Array:Int16Array)(m.buffer); other[0]=big?5n:5; if(m[2]!=v[2]&&!(C===Float16Array)) log.push('mixed '+C.name);
  if (typeof structuredClone==='function') { var sc=structuredClone(a); if(dump(sc)!==dump(a)) log.push('clone '+C.name)}
}
var im=new Float64Array([1,2]).buffer; if(im.transferToImmutable){var ii=new Float64Array(im.transferToImmutable()); ii[0]=5; if(ii[0]!==1) log.push('immutable')}
var z=new Float64Array(0); if(z.length||z.fill(1).length||z.slice().length||new Float32Array(z).length||z.reverse().length) log.push('zero');
log.length?log.join('\n'):'ok'
        """
    }
}
