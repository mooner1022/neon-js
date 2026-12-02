// Microbenchmarks of single operations: each B[name](n) runs the operation n times and returns a checksum; the output is
// "name ns/op", the best of five timed runs after the function is past the JIT's thresholds. Runs on the NeonJS CLI and
// on node. One benchmark per process gives numbers that do not depend on what ran before (bench/micro.sh does that):
//   neonjs --adaptive -e "var ONLY='objSpread'" bench/micro.js       node bench/micro.js objSpread
// ONLY is a name, or "~text" for every name containing text; TARGET_MS (default 150) is the length of a timed run.
"use strict";
var out = typeof print === "function" ? print : function (s) { console.log(s); };
var now = typeof performance !== "undefined" && performance.now ? function () { return performance.now(); } : function () { return Date.now(); };
var B = {};

// ---- classes
class Base { constructor(x) { this.x = x; } f() { return this.x; } }
class Derived extends Base { constructor(x) { super(x); this.y = 1; } f() { return super.f() + this.y; } }
class DerivedDefault extends Base { }
class FieldsConst { x = 1; y = 2; z = 3; }
class FieldsExpr { x = 1; y = this.x + 1; z = [this.y]; }
class FieldsPrivate { x = 1; y = 2; #z = 3; get z() { return this.#z; } }
class FieldsDerived extends Base { y = 2; z = 3; }
B.newBase = function (n) { var s = 0; for (var i = 0; i < n; i++) s += new Base(i).x; return s; };
B.newDerived = function (n) { var s = 0; for (var i = 0; i < n; i++) s += new Derived(i).x; return s; };
B.newDerivedDefault = function (n) { var s = 0; for (var i = 0; i < n; i++) s += new DerivedDefault(i).x; return s; };
B.superMethodCall = function (n) { var o = new Derived(1), s = 0; for (var i = 0; i < n; i++) s += o.f(); return s; };
B.fieldsConst = function (n) { var s = 0; for (var i = 0; i < n; i++) s += new FieldsConst().z; return s; };
B.fieldsExpr = function (n) { var s = 0; for (var i = 0; i < n; i++) s += new FieldsExpr().y; return s; };
B.fieldsPrivate = function (n) { var s = 0; for (var i = 0; i < n; i++) s += new FieldsPrivate().z; return s; };
B.fieldsDerived = function (n) { var s = 0; for (var i = 0; i < n; i++) s += new FieldsDerived(i).z; return s; };

// ---- iteration
var A1000 = []; for (var k = 0; k < 1000; k++) A1000.push(k);
var A3 = [1, 2, 3];
B.arrForOf = function (n) { var s = 0; for (var i = 0; i < n; i += 1000) for (var x of A1000) s += x; return s; };
B.arrForOfSmall = function (n) { var s = 0; for (var i = 0; i < n; i++) for (var x of A3) s += x; return s; };
B.arrIndexLoop = function (n) { var s = 0; for (var i = 0; i < n; i += 1000) for (var j = 0; j < A1000.length; j++) s += A1000[j]; return s; };
B.arrDestructure = function (n) { var s = 0; for (var i = 0; i < n; i++) { var [a, b] = A3; s += a + b; } return s; };

// ---- objects
var O3 = { x: 1, y: 2, z: 3 };
B.objSpread = function (n) { var o; for (var i = 0; i < n; i++) o = { ...O3 }; return o.z; };
B.objSpreadAdd = function (n) { var s = 0; for (var i = 0; i < n; i++) { var o = { ...O3, w: i }; s += o.w; } return s; };
B.objSpreadClass = function (n) { var b = new Derived(1), o; for (var i = 0; i < n; i++) o = { ...b }; return o.y; };
B.objRest = function (n) { var s = 0; for (var i = 0; i < n; i++) { var { x, ...r } = O3; s += r.z; } return s; };
B.objAssign = function (n) { var s = 0; for (var i = 0; i < n; i++) { var o = Object.assign({}, O3); s += o.z; } return s; };
B.objAssignInto = function (n) { var o = { x: 0, y: 0, z: 0 }; for (var i = 0; i < n; i++) Object.assign(o, O3); return o.z; };

// ---- cheap builtins and predicates
var MIX = [[1], {}, "x", [2]];
var NUMS = [1, 2.5, 3];
B.arrayIsArray = function (n) { var s = 0; for (var i = 0; i < n; i++) if (Array.isArray(MIX[i & 3])) s++; return s; };
B.objectIs = function (n) { var s = 0; for (var i = 0; i < n; i++) if (Object.is(i, i)) s++; return s; };
B.typeofNum = function (n) { var s = 0; for (var i = 0; i < n; i++) if (typeof NUMS[i % 3] === "number") s++; return s; };
B.typeofMix = function (n) { var s = 0; for (var i = 0; i < n; i++) if (typeof MIX[i & 3] === "object") s++; return s; };
B.mathImul = function (n) { var s = 0; for (var i = 0; i < n; i++) s = (s + Math.imul(i, 3)) | 0; return s; };
B.mathAbs = function (n) { var s = 0; for (var i = 0; i < n; i++) s += Math.abs(i - 500); return s; };

var only = typeof ONLY !== "undefined" ? ONLY : (typeof process !== "undefined" && process.argv[2]) || "";
var TARGET = typeof TARGET_MS !== "undefined" ? TARGET_MS : 150;
function measure(name) {
  var f = B[name], n = 1000;
  for (var w = 0; w < 2500; w++) f(300);   // past the call-count thresholds
  for (;;) { var t0 = now(); f(n); var dt = now() - t0; if (dt > TARGET / 3 || n > 4e8) break; n *= dt < 1 ? 16 : 3; }
  for (var w = 0; w < 3; w++) f(n);
  var best = Infinity;
  for (var r = 0; r < 5; r++) { var t0 = now(); f(n); var dt = now() - t0; if (dt < best) best = dt; }
  out(name + " " + (best * 1e6 / n).toFixed(2));
}
var names = Object.keys(B);
for (var q = 0; q < names.length; q++) if (!only || names[q] === only || (only[0] === "~" && names[q].indexOf(only.slice(1)) >= 0)) measure(names[q]);
