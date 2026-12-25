package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.runtime.JSBigInt
import dev.mooner.neonjs.runtime.JSSymbol
import dev.mooner.neonjs.runtime.Shape
import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op

/**
 * The operations JavaScript's builder makes besides its bytecode's ([Op]): parameters, TDZ checks, what a call compiled
 * inlined binds (`this`, the environment, a construction's object and result), and the speculations (number checks,
 * shape-guarded slots, global cells, builtins computed in place). Numbered from 2000, past the core's ([Ir]).
 */
object JsIr {
    /** (no inputs) a parameter: [Inst.a] is its index. */
    const val PARAM = 2000
    /** (value) a TDZ check of a register's value: ReferenceError if uninitialized, [Inst.a] the name's constant. */
    const val CHECK_TDZ = 2001
    /**
     * (fn, this) `this` as a call of fn binds it (JitRt.inlineThis), [Inst.a] 1 where that is the value given or the
     * closure's own (strict code, arrows: nothing allocated, LICM may move it); (fn) its environment.
     */
    const val INLINE_THIS = 2002
    const val CLOSURE_ENV = 2003
    /**
     * (value) the value as a number (CHECK_NUMBER, a double) or an int32 (CHECK_INT32, not -0), where the profile only
     * saw such values: anything else exits to [Inst.state], after the instruction that produced it.
     */
    const val CHECK_NUMBER = 2004
    const val CHECK_INT32 = 2005
    /**
     * (obj) a property read through the shapes a monomorphic cache saw: [Inst.a] indexes the receiver's shape in the
     * graph's data, [Inst.c] the shapes of the prototypes up to the holder (or -1: an own property), [Inst.b] the slot.
     * (obj, value) STORE_SLOT writes an own property so. Another shape exits to [Inst.state], before the instruction.
     */
    const val LOAD_SLOT = 2006
    const val STORE_SLOT = 2007
    /**
     * Global variables through the entry their site's cache held (GlobalCache), an exit to [Inst.state], before the
     * instruction, for anything else. A lexical one: () GLOBAL_BINDING, the binding [Inst.b] of the global environment
     * whose token the graph's data holds at [Inst.a]; (binding) LOAD_GLOBAL_LEX, its value (with [Inst.c] 1 a constant's),
     * and (binding, value) STORE_GLOBAL_LEX, both with the binding's token and index as well, an exit where it is not
     * initialized. A property of the global object: () CHECK_EPOCH, that no lexical variable was declared since
     * ([Inst.a]: GlobalEnv.lexicalEpoch), and () GLOBAL_OBJECT, whose slot is read and written as any object's.
     */
    const val LOAD_GLOBAL_LEX = 2008
    const val GLOBAL_BINDING = 2009
    const val STORE_GLOBAL_LEX = 2090
    const val GLOBAL_OBJECT = 2091
    const val CHECK_EPOCH = 2092
    /**
     * (fn) the guard of a builtin computed in place: unless fn is a builtin of intrinsic [Inst.a] (NativeFunction.
     * intrinsic), an exit to [Inst.state], before the CALL. (args) MATH: that builtin's result, a double, as its Java
     * method computes it (MathIntrinsic), the arguments taken to numbers first.
     */
    const val CHECK_INTRINSIC = 2010
    const val MATH = 2011
    /**
     * (obj, value) a property added through the transition a monomorphic cache saw (PropCache.ADD): the receiver's shape
     * [Inst.a] (data index), the prototypes' [Inst.c] (or -1), then the map moves to shape [Inst.b] with the value
     * appended (PropertyMap.addTransition); another shape, a prototype's, or an object not extensible exits to
     * [Inst.state], before the instruction.
     */
    const val ADD_SLOT = 2012
    /**
     * (obj) `obj.length` where the profile saw int32s: an array's (its length an int32) or a string's; anything else
     * exits to [Inst.state], before the instruction.
     */
    const val LENGTH = 2013
    /**
     * (fn) the object a construction (`new`) of fn compiled inlined gives its body as `this` (JitRt.newThis); (fn,
     * newTarget) that of a super() compiled inlined, its prototype new.target's (JitRt.newThisFor). [Inst.a] is 1 for a
     * class constructor with instance elements (its fields are defined first: code runs); (value, obj)
     * CONSTRUCT_RESULT, the result of such a body's return: the value where it is an object, else obj.
     */
    const val NEW_THIS = 2014
    const val CONSTRUCT_RESULT = 2015
    /**
     * (pair) element [Inst.a] of the Object[] a helper returned for two values: MAKE_CLASS's (whose own result is that
     * pair) prototype, then constructor.
     */
    const val PART = 2016
    /**
     * (string, index) `string.charCodeAt(index)` behind CHECK_INTRINSIC (MathIntrinsic.CHAR_CODE_AT), a double: a JS
     * string's code unit at an int index in place, NaN past its ends; anything else through the builtin's steps
     * (StringBuiltins.charCodeAt: `this` made a string, which may run code).
     */
    const val CHAR_CODE = 2017
    /**
     * (value) the promise an AWAIT of kind [Inst.a] (AWAIT, AWAIT_IGNORE, AWAIT_CATCH) waits for (JitRt.awaitValue),
     * made in the code (its exceptions are the function's, its handlers' to catch) before the suspension.
     */
    const val AWAIT_VALUE = 2018
    /**
     * (value) where an AWAIT resumed, the value it resumed with: thrown where the promise was rejected
     * (JitRt.awaitResumed), as the interpreter throws it at the AWAIT, through the same handlers.
     */
    const val AWAIT_RESUMED = 2019
    /**
     * yield* (the bytecode's YSTAR, YSTAR_ASYNC_CALL, YSTAR_ASYNC_RESULT, kind [Inst.a]) is one step (JitRt.ystar) whose
     * result says whether the delegation is done: YSTAR_DONE (result), whether it is; YSTAR_VALUE (result), the value
     * on the stack after it (what to yield, or the delegation's value); YSTAR_MODE (result, mode), the mode register
     * after it (its new mode where done, else the one it had).
     */
    const val YSTAR_DONE = 2020
    const val YSTAR_VALUE = 2021
    const val YSTAR_MODE = 2022
    /**
     * `await using`'s DISPOSE_STEP (disposal -- awaitValue more) as two: DISPOSE_MORE (disposal), whether a resource is
     * left to dispose of (stepping to it); DISPOSE_AWAIT_VALUE (disposal, more), what to await for it, undefined where
     * none is left.
     */
    const val DISPOSE_MORE = 2023
    const val DISPOSE_AWAIT_VALUE = 2024
    /**
     * (obj) a method of a host object read through the member its site's cache held (HostObject.getAt): the function
     * bound to obj where obj is a host object of the member's class ([Inst.a] indexes the HostMember in the graph's
     * data); anything else exits to [Inst.state], before the instruction. (fn, this, args) HOST_CALL: a CALL of such
     * a function, [Inst.a] arguments, made through the method's generated invoker where it has one (HostInvoker; the
     * call's own instruction, which the JVM profiles and inlines there), else as any call.
     */
    const val HOST_METHOD = 2025
    const val HOST_CALL = 2026
    /**
     * (obj) a GET_PROP ([Inst.a]: its site's constant) of a field or a bean property of a host object, read through
     * the member the site's cache held ([Inst.b] indexes the HostMember in the graph's data): the member's generated
     * invoker called in place where obj is a host object of the member's class and the invoker has run; anything else
     * as the GET_PROP reads it (no exit).
     */
    const val HOST_GET = 2027
    /**
     * (obj, values) a run of ADD_SLOTs of one object as one instruction (IrBuilder.fuseAdds): the first one's checks
     * ([Inst.a], [Inst.c], its exit; the others had none left), then all the values, and the last one's shape ([Inst.b]).
     */
    const val ADD_SLOTS = 2028
    /**
     * (args) a builtin that gives a boolean, computed in place behind CHECK_INTRINSIC ([Inst.a]: MathIntrinsic.IS_ARRAY,
     * Array.isArray: an array at once, a proxy through Ops.isArray, which throws for a revoked one;
     * MathIntrinsic.OBJECT_IS, Object.is: ints and numbers compared as such).
     */
    const val PREDICATE = 2029
    /**
     * (value) `typeof value === "name"` as one test (the builder's, of a TYPEOF compared with a string constant by ===,
     * !==, == or !=): [Inst.a] is the type ([JsIr.typeCode]), [Inst.b] 1 where the comparison is negated. A value whose
     * kind says its type is a constant.
     */
    const val TYPEOF_IS = 2030
    /**
     * In a derived constructor compiled inlined: (old) CHECK_UNINIT, before super()'s result becomes `this`: a
     * ReferenceError where `this` (old) is initialized already (INIT_THIS_REG's check; the caller's frame is not
     * written); (result) DERIVED_RESULT, after the body, the construction's result for what its DERIVED_RETURN gave:
     * the object, else the errors Interpreter.constructClosure throws (a value neither an object nor undefined, a
     * `this` never initialized), thrown where the construction is.
     */
    const val CHECK_UNINIT = 2031
    const val DERIVED_RESULT = 2032
    /** (fn) the home object of closure fn (a method's, for `super`), undefined where it has none: LOAD_HOME in a call compiled inlined. */
    const val CLOSURE_HOME = 2033
    /**
     * Element accesses in place, of the form [Inst.a] the profile saw ([dev.mooner.neonjs.compiler.ElemForm]: an
     * array's dense elements, or a typed array's of one type). Each exits to its state, before the bytecode's
     * instruction, where the access is not of that form; none runs code, so what they read of the array itself moves
     * out of loops.
     * - (obj) ELEM_OBJ: obj, an array (a typed array of the element type).
     * - (obj') ELEM_DATA: the Java array that holds its elements.
     * - (obj') ELEM_LEN, ELEM_OFF: for a view of a part of its buffer, its length and the index of its first element in
     *   that array (of its first byte where the buffer holds bytes).
     * - (data, key[, length, offset]) ELEM_LOAD: the element at key, a number; one that is not there (a hole, an index
     *   out of range) exits.
     * - (data, key, value[, length, offset]) ELEM_STORE: value (a number, for a typed array) written there; past a typed
     *   array's end nothing, past an array's elements an exit.
     * - (obj', key) ELEM_KEY: TO_KEY_FOR_BASE of a number key: the number.
     *
     * An array has its elements boxed (JSArray.elems) or, numbers alone, unboxed (JSArray.nums). [Inst.a] of ELEM_DATA and the
     * accesses says which the code takes ([dev.mooner.neonjs.compiler.ElemForm]):
     * - ARRAY, boxed: (data, key) ELEM_LOAD, (data, key, value) ELEM_STORE.
     * - NUMS, unboxed: (data, key, length) ELEM_LOAD and (data, key, value, length) ELEM_STORE, of doubles. ELEM_DATA with
     *   [Inst.b] 1 unboxes those of an array that has only numbers.
     * - EITHER: (data, key, nums, length) ELEM_LOAD, (data, key, value, nums, length) ELEM_STORE, nums being null where they
     *   are boxed. ELEM_LOAD with [Inst.b] 1 gives a number as a double, and exits for another element.
     * A typed array of BigInts: ELEM_LOAD gives the BigInt, or with [Inst.b] 1 its 64 bits ([BigWords]); ELEM_STORE takes either.
     * [Inst.c] of an ARRAY ELEM_LOAD: [ELEM_USED] where what takes the element exits for anything but an object, [ELEM_OBJECT]
     * where the load itself exits for a number; of an EITHER one: [ELEM_NUMBERS] where only numbers were seen there.
     * [Inst.known] [ELEM_WITHIN]: the key is known to be one of the dense elements', a hole's perhaps.
     * (obj') ELEM_NUMS is an array's nums, with [Inst.known] 1 for code that stores numbers there (JSArray.wanted, [Unboxing]), DENSE_LEN how
     * many elements it has there.
     */
    const val ELEM_OBJ = 2034
    const val ELEM_DATA = 2035
    const val ELEM_LEN = 2036
    const val ELEM_OFF = 2037
    const val ELEM_LOAD = 2038
    const val ELEM_USED = 1
    const val ELEM_OBJECT = 2
    const val ELEM_NUMBERS = 3
    /** The load gives a hole as it is, for ELEM_PRESENT alone. */
    const val ELEM_HOLES = 4
    const val ELEM_WITHIN = 1
    const val ELEM_STORE = 2039
    const val ELEM_KEY = 2040
    /**
     * (obj, accessor) `obj.length` of a typed array, the property's accessor read as LOAD_SLOT reads a prototype's
     * slot: its getter must be the builtin one; anything else exits to [Inst.state], before the instruction.
     */
    const val TYPED_LENGTH = 2041

    /**
     * Strings in place. (value) CHECK_STRING: a string as the java.lang.String it is (a rope's flat one); anything else
     * exits to [Inst.state], before the instruction. (the string checked) STRING_SLOT: a data property of String.prototype
     * (or, of a number checked, [Inst.c] 1, of Number.prototype) read
     * through the shape the site's cache saw ([Inst.a] in the graph's data, slot [Inst.b]), else an exit.
     * (string, index) CHAR_AT: the character there as a string, "" past the ends as charAt gives it, or, of `s[i]`
     * ([Inst.a] 1), an exit for an index that is not one of the string, or ([Inst.a] 2) undefined past its end and before its start.
     */
    const val CHECK_STRING = 2042
    const val STRING_SLOT = 2043
    const val CHAR_AT = 2044
    /** [Inst.a] of the CHAR_AT, or the CHAR_CODE made of it, that is undefined (NaN) where there is no character. */
    const val CHAR_OPEN = 2
    /** [Inst.c] of the CHAR_CODE made of a charAt at a number: an int, -1 (below any character, as "" is) where there is none. */
    const val CHAR_LESS = 3
    /**
     * (fn, this, args) builtin [Inst.a] (MathIntrinsic.isInPlace) behind its CHECK_INTRINSIC, called as JitRt has it for
     * the usual receiver, no argument array made; another receiver's call is made as any.
     */
    const val BUILTIN = 2045
    /**
     * Virtual instructions (Inst.virtual), for the exits whose state holds what the code has in another form: (number,
     * number) HELD_NUMBER, the exact result of arithmetic [Inst.a] made on ints that wrap (IrBuilder.lowBits); (code
     * unit) HELD_CHAR, the character compared as a code unit (IrBuilder.compareCharacters), [Inst.a] being the CHAR_AT's.
     */
    const val HELD_NUMBER = 2046
    const val HELD_CHAR = 2047

    /**
     * (fn, this, callback) the call of a builtin whose steps are built in place as bytecode ([HostedSite], [Inst.a] in
     * the graph's data): the function that code is the code of, for the frames of exits in it; an exit to
     * [Inst.state], before the CALL, where the call has to be made (JitRt.hosted).
     */
    const val HOSTED_ENTER = 2048

    /**
     * Array literals and what array patterns read of them ([ArrayPatterns]).
     * - (values) ARRAY_LITERAL: a new array of them; virtual, one not made.
     * - () PLAIN_ITERATION, (value) PLAIN_ITERABLE: that iterating a new array, or the value (then an array, the result),
     *   is only reading its elements (Iteration.plainIterable), else an exit to [Inst.state], before the GET_ITERATOR.
     * - (array) ARRAY_ITEM: its element [Inst.a]; one that is not there (past the end, a hole) exits, before the
     *   ITER_STEP_U. ARRAY_REST: a new array of its elements from [Inst.a] on; exits where one is not there.
     * - (array) HELD_ITERATOR, virtual: the iterator record of the array after [Inst.a] steps, [Inst.b] 1 where done.
     * - Where a pattern alone takes the value of an ITER_STEP (its [Inst.c] 1), that is not the array but what holds a
     *   Map's key and value for the time being (Iteration.stepEntry), PLAIN_ITERABLE's result (its [Inst.a] 1) too, and an
     *   ARRAY_ITEM (its [Inst.b] 1) reads either. (value) HELD_ENTRY, virtual: the array.
     */
    const val ARRAY_LITERAL = 2054
    const val PLAIN_ITERATION = 2055
    const val PLAIN_ITERABLE = 2056
    const val ARRAY_ITEM = 2057
    const val ARRAY_REST = 2058
    const val HELD_ITERATOR = 2059
    const val HELD_ENTRY = 2095
    /** (string) No longer appended to in place by the activation, which may own it ([Appends]): something else takes it. */
    const val CLOSE_STRING = 2096
    /**
     * (iterator record) ITER_FUNCTION: its next method, ITER_OBJECT: the iterator that is called on (null for an array
     * iterated directly, whose next method is a builtin): what an ITER_STEP calls, for a call of it built in place
     * (IrBuilder.iterNext). Neither ever changes for a next method that is a function of the program.
     */
    const val ITER_FUNCTION = 2097
    const val ITER_OBJECT = 2098
    /** The realm's Array.prototype, whose arrays start with shape [Inst.a], else an exit to [Inst.state]. */
    const val ARRAY_PROTO = 2099
    /** (v e1..en) What the array of e1..en, not made, has v at: whether includes finds it ([Inst.a] 0), the index of indexOf (1). */
    const val ONE_OF = 2100
    /**
     * A for-of of an array without its iterator ([ArrayLoops]): (array, index) ARRAY_STEP, the element there, NotFound past
     * the array's end (only while the loop is built: its steps are those of a loop over the indices). (index) NEXT_INDEX: one
     * more. A HELD_ITERATOR of an array and an index is the iterator there, an ITER_CLOSE_THROW of both closes it.
     * (array, index) ARRAY_END: the index is past the dense elements and at the array's end, or an exit to [Inst.state].
     */
    const val ARRAY_STEP = 2101
    const val NEXT_INDEX = 2102
    /** See [ELEM_OBJ]. */
    const val DENSE_LEN = 2103
    const val ELEM_NUMS = 2104
    /**
     * (array) The array, one that elements may be pushed to and popped from as they lie (JSArray.appendable), else an exit to
     * [Inst.state]. Only code that runs changes that: an element pushed to a prototype is a plain one, which has no say in it.
     */
    const val APPENDABLE = 2105
    const val ARRAY_END = 2106
    /**
     * (value) The conditional jump [Inst.a] on it goes the one way it always went, [Inst.b] (ValueProfile.WAY_TAKEN or
     * WAY_NOT), or an exit to [Inst.state], before the jump: the interpreter goes the other.
     */
    const val CHECK_WAY = 2107

    /**
     * BigInts of 64 bits as longs ([BigWords]), their kind JT.S64 or JT.U64 ([Inst.b] but where the instruction says it).
     * - (BigInt) BIG_BITS: its low 64 bits, all of it where the kind has room for it; (int) BIG_INT: `BigInt` of it.
     * - (bits...) BIG_OP: the low 64 bits of what operator [Inst.a] gives, a shift by [Inst.c], a division of unsigned ones
     *   where that is 1; or [BIG_COPY], [BIG_UNSIGNED] and [BIG_SIGNED] (asUintN and asIntN of [Inst.c] bits).
     * - (bits) BIG_BOX: the BigInt; BIG_NUMBER: `Number` of it. (bits, bits) BIG_COMPARE: comparison [Inst.a], of
     *   unsigned ones where [Inst.b] is 1; (bits) with 0 where [Inst.c] is 1.
     * - (values) HELD_BIG, virtual: what operator [Inst.a] gives (a shift by [Inst.c]), where the code has its low bits only.
     */
    const val BIG_BITS = 2108
    const val BIG_INT = 2109
    const val BIG_OP = 2110
    const val BIG_BOX = 2111
    const val BIG_COMPARE = 2112
    const val BIG_NUMBER = 2113
    const val HELD_BIG = 2114

    /**
     * Loads at an index that is none of an element too (IrBuilder.openElement). (obj', key) ELEM_ABSENT: an exit unless reading
     * the array there gives undefined and does no more. (value, obj', key) ELEM_PRESENT: the value, which ELEM_LOAD with
     * [ELEM_HOLES] gave, or undefined for a hole, with an exit as ELEM_ABSENT's.
     */
    const val ELEM_ABSENT = 2115
    const val ELEM_PRESENT = 2116
    /** (key, count): whether the key, a number, is one of 0 until count (one with a fraction between them too). */
    const val ELEM_IN = 2117
    /**
     * (array, key, value) `array[key] = value` of an [APPENDABLE] array, the key one of its elements or the next after them
     * ([ElemForm.OPEN] of a store); an exit to [Inst.state], before the instruction, for any other.
     */
    const val ELEM_NEXT = 2121
    const val BIG_COPY = -1
    const val BIG_UNSIGNED = -2
    const val BIG_SIGNED = -3
    /** [Inst.c] of an ADD that appends to its left operand in place, where the activation owns that ([Appends]). */
    const val APPENDS = 1

    /**
     * Private elements through what their site's cache held: (value) CHECK_IS, an exit to [Inst.state] where the value is
     * not the object the graph's data holds at [Inst.a] (the private name: another evaluation of the class has another).
     * (element) PRIVATE_METHOD: the function of a private method, read from its slot (LOAD_SLOT).
     */
    const val CHECK_IS = 2060
    const val PRIVATE_METHOD = 2061

    /**
     * ([env]) a variable of an environment, that of the activation or the input's (an inlined body's: its closure's):
     * [Inst.b]'s of the one [Inst.a] out. [Inst.c]: [ENV_CONSTANT], it never changes once initialized; [ENV_CHECKED], an exit
     * to [Inst.state], before the instruction, where it is not initialized.
     */
    const val ENV_LOAD = 2062
    const val ENV_CONSTANT = 1
    const val ENV_CHECKED = 2

    /**
     * Whether the slot LOAD_SLOT [i] reads may hold no value yet (PropertyMap.LAZY: a function's `prototype`): it is read
     * as a value only, and not written in place.
     */
    fun lazySlot(g: Graph, i: Inst) = lazySlot(if (i.c < 0) g.data[i.a] as Shape else (g.data[i.c] as Array<*>).let { if (it.isEmpty()) g.data[i.a] else it.last() } as Shape, i.b)
    fun lazySlot(shape: Shape, slot: Int) = slot >= 2 && slotKey(shape, slot).let { it == null || it == "prototype" }

    /**
     * The key of [slot] of [shape]; null where this thread does not see it: the one that runs the context may have put
     * the layout's entries into a larger array since, for shapes that go on from this one, and nothing orders that.
     */
    fun slotKey(shape: Shape, slot: Int): Any? = shape.layout!!.keys.getOrNull(slot)

    /**
     * Whether a write of [slot] of an object of shape [shape] may change what iterating an array is (Iteration.plainIteration):
     * that is what its prototypes have as Symbol.iterator, `next` and `return`.
     */
    fun iterationSlot(shape: Any?, slot: Int): Boolean {
        val key = slotKey(shape as? Shape ?: return true, slot)
        return key == null || key === JSSymbol.iterator || key == "next" || key == "return"
    }

    /** (accessor -- fn) the getter, or (a = 1) the setter, of an accessor property's slot. */
    const val ACCESSOR = 2063
    /**
     * `new` of a constructor whose instances' prototype is known not to change (CodeBlock.instances), in place of
     * NEW_THIS. (fn) CTOR_PROTO: the `prototype` of new.target, in slot [Inst.b] of its shape [Inst.a], whose plain
     * objects start from the shapes [Inst.c] (JSObject.childShapes); exits to [Inst.state] where any of this is not so.
     * (fn) CHECK_PLAN: exits unless what the class's instances get is what plan [Inst.a] says (vm.InstancePlan), which
     * ADD_SLOTs after the object then add. (prototype) NEW_INSTANCE: a plain object with no properties, of the empty
     * shape [Inst.a]. DATA: the object at [Inst.a] of the code's data. (prototype values) HELD_OBJECT, virtual: such an
     * object, with the properties of shape [Inst.a], that only exits see (MadeObjects).
     */
    const val CTOR_PROTO = 2064
    /**
     * (obj) exits to [Inst.state] unless the object is of shape [Inst.a] of the code's data; (prototype) unless it and
     * its prototypes are of those at [Inst.a], an array: nothing in them, then, is in the way of a property added to an
     * object of that prototype (PropCache.ADD's chain).
     */
    const val CHECK_SHAPE = 2069
    const val CHECK_CHAIN = 2070
    const val CHECK_PLAN = 2065
    const val NEW_INSTANCE = 2066
    const val DATA = 2067
    const val HELD_OBJECT = 2068
    /**
     * `instanceof` a function whose instances are told by its `prototype` alone (IrBuilder.instanceOf): (value, prototype)
     * whether that is among the value's prototypes; [Inst.a] 1: or the value itself (the prototype of an object made
     * here). Exits to [Inst.state] at a proxy, and where the prototype is no object.
     */
    const val INSTANCE_OF = 2071
    /** (value) the value, an exit to [Inst.state] where it is no object of the class [Inst.a], a letter of [Direct]'s. */
    const val CHECK_CLASS = 2072

    /**
     * The realm's Object.prototype, whose plain objects start from the shapes [Inst.a] of the code's data
     * (JSObject.childShapes), or an exit to [Inst.state]: the prototype of an object literal, a NEW_INSTANCE too.
     */
    const val OBJECT_PROTO = 2073
    /**
     * (obj) exits to [Inst.state] unless the object is of shape [Inst.a] of the code's data and its prototypes of those at
     * [Inst.c] (an array; -1: it has none), where a property the cache asked for is absent (PropCache.ABSENT).
     */
    const val CHECK_ABSENT = 2074
    /**
     * (value) The value, or an exit to [Inst.state] unless it is a plain array of [Inst.a] elements (-1: of any number;
     * [Inst.b] 1: that iterating gives as they are). Its elements follow as ARRAY_ITEMs: a spread argument's, `apply`'s
     * (their [Inst.b] 2: undefined past its end).
     */
    const val ARRAY_OF = 2075
    /**
     * (fn, this, values..., array) The call of fn with [Inst.a] values and the elements of an ARRAY_OF of any number ([Inst.a]
     * -1), where the function it calls does not say how many it reads: an Op.CALL otherwise, [Inst.b] as there.
     */
    const val CALL_LIST = 2118
    /**
     * A regexp literal that only its `test` sees (IrBuilder.literalTests): () REGEXP_PROTO, the prototype the realm's
     * literals have, an exit to [Inst.state] where none was made yet; () HELD_REGEXP, virtual: the literal of the site
     * [Inst.a] of the code's data.
     */
    const val REGEXP_PROTO = 2119
    const val HELD_REGEXP = 2120
    /** (fn) Throws what Function.prototype.call ([Inst.a]: MathIntrinsic.FN_CALL) or apply does where fn is no function. */
    const val CHECK_FUNCTION = 2076
    /**
     * (fn) CHECK_BOUND: fn, an exit to [Inst.state] unless it is a function bound to [Inst.a] arguments (BoundFunction).
     * (bound) BOUND_PART: what it is bound to, which never changes: the function (-2), `this` (-1), argument [Inst.a].
     */
    const val CHECK_BOUND = 2093
    const val BOUND_PART = 2094
    /**
     * A call's arguments where its function makes no object of them (Op.ARGS_LENGTH...). () ARGS_ARRAY: the frame's, an
     * exit to [Inst.state] where there is an object (Rt.argumentsObject); (values), [Inst.a] 1: those of a body built in
     * place, which may be none. On such an array: (array) ARGS_COUNT: how many; (array key) ARGS_ITEM: the one at key,
     * undefined past them, an exit where key is no index or Object.prototype has something there; (array) CHECK_ARGS
     * exits unless they are [Inst.a].
     */
    const val ARGS_ARRAY = 2077
    const val ARGS_COUNT = 2078
    const val ARGS_ITEM = 2079
    const val CHECK_ARGS = 2080

    /**
     * (obj) a property read through the shapes a cache of several entries saw ([SlotCases] at [Inst.a] of the graph's
     * data): the slot of the first whose shapes are the object's and its prototypes'. An object of none of them exits to
     * [Inst.state], before the instruction; with [Inst.b] 1 (where that happened before) it is read as GET_PROP reads it.
     */
    const val LOAD_SLOTS = 2081
    /** (obj, value) an own property written so; with [Inst.b] 1 as PUT_PROP writes it. */
    const val STORE_SLOTS = 2082

    /**
     * Environments as values of the code (Environments): () the activation's at its start; (parent) a scope entered, its
     * ScopeInfo constant [Inst.a] of the body's code; (env) a loop's for its next iteration, the variables as they are;
     * (env) the one around it. ENV_LOAD, STORE_ENV (value env), the checks and what makes functions take theirs as an input.
     */
    const val FRAME_ENV = 2083
    const val NEW_ENV = 2084
    const val COPY_ENV = 2085
    const val ENV_PARENT = 2086

    /**
     * Scopes and functions not made (VirtualEnvironments): () STAND_IN, a function of a code block, for the records of the
     * calls compiled inlined ([StandIn] at [Inst.a] of the graph's data). Virtual, made by exits: (parent, variables)
     * HELD_ENV, an environment ([Inst.a]: its ScopeInfo in the data); (env[, this]) HELD_CLOSURE, a function ([Inst.a]: its
     * code). One of the variables may be a function of that environment.
     */
    const val HELD_ENV = 2087
    const val HELD_CLOSURE = 2088
    const val STAND_IN = 2089

    /**
     * The cases of a LOAD_SLOTS or STORE_SLOTS: the receiver's shape and the prototypes' (or -1: an own property), as indices of the
     * graph's data, and the slot; and the constant of the instruction's PropSite.
     */
    class SlotCases(@JvmField val shapes: IntArray, @JvmField val chains: IntArray, @JvmField val slots: IntArray, @JvmField val site: Int)

    /** Of an Op.CALL, [Inst.b]: it is a tail call, of a body built in place; it is the call `call` or `apply` makes. */
    const val CALL_TAIL = 1
    const val CALL_THROUGH = 2

    /** Whether [v] is a java.lang.String for sure (for-in's key: where the loop goes on, the only place that takes it). */
    fun isString(v: Value) = v is Inst && (v.op == CHECK_STRING || v.op == CHAR_AT && v.a != CHAR_OPEN || v.op == NUMBER_STRING || v.op == Op.FOR_IN_NEXT ||
        v.op == DIRECT && Direct.entries[v.a].result == 'S') || v is Const && v.value is String

    /**
     * The arithmetic that gives an int of int inputs where the builder gave it a state (Kinds): an exit to that state,
     * before the instruction, where the result is not an int32 (or is -0).
     */
    fun intArith(op: Int) = op == Op.ADD || op == Op.SUB || op == Op.MUL || op == Op.MOD || op == Op.INC || op == Op.DEC || op == Op.NEG

    /** The types typeof names, as [TYPEOF_IS]'s operand; -1 for another string (no value has it). */
    const val T_UNDEFINED = 0
    const val T_OBJECT = 1
    const val T_BOOLEAN = 2
    const val T_NUMBER = 3
    const val T_STRING = 4
    const val T_SYMBOL = 5
    const val T_BIGINT = 6
    const val T_FUNCTION = 7
    fun typeCode(name: String): Int = when (name) {
        "undefined" -> T_UNDEFINED
        "object" -> T_OBJECT
        "boolean" -> T_BOOLEAN
        "number" -> T_NUMBER
        "string" -> T_STRING
        "symbol" -> T_SYMBOL
        "bigint" -> T_BIGINT
        "function" -> T_FUNCTION
        else -> -1
    }

    /**
     * A number property read and written again ([IrBuilder.cells]) through its slot's cell (PropertyMap.NumberCell),
     * the shape in the graph's data ([Inst.a]) and the slot ([Inst.b]) those of the LOAD_SLOT they stand for.
     * - (obj) SLOT_CELL: the slot's cell, made in place of the box where the slot holds one; another shape or a value
     *   that is no number exits to its state, before the read (the second noted at [Inst.c], the number check's pc).
     * - (cell) CELL_LOAD: the number; (cell, number) CELL_STORE: written there.
     * A cell held stays the slot's: whatever may give the slot another value or box is not between its load and its
     * uses, and the code reads a slot whose cells it holds without putting a box there (JsCodegen.slotValue).
     */
    const val SLOT_CELL = 2049
    const val CELL_LOAD = 2050
    const val CELL_STORE = 2051

    /** (number) Number.prototype.toString of it behind CHECK_INTRINSIC, with radix [Inst.a]: a java.lang.String. */
    const val NUMBER_STRING = 2052

    /**
     * (the `this` and arguments it looks at) Builtin [Inst.a] of [Direct.entries] behind its CHECK_INTRINSIC and checks of
     * its operands: the static method called, computing its result only. With a state: leaves to it, before the call, where
     * the method says the builtin has to do it.
     */
    const val DIRECT = 2053

    /** Whether [v] is a number as far as its operation says (an arithmetic one of BigInts is not): a guess to choose by. */
    fun likelyNumber(v: Value) = when {
        v is Const -> v.value is Double
        v !is Inst -> false
        else -> when (v.op) {
            CHECK_NUMBER, CHECK_INT32, MATH, CHAR_CODE, LENGTH, TYPED_LENGTH, CELL_LOAD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.BAND, Op.BOR, Op.BXOR,
            Op.SHL, Op.SAR, Op.SHR, Op.INC, Op.DEC, Op.TO_NUMBER, Op.TO_NUMERIC -> true
            DIRECT -> Direct.entries[v.a].result.let { it == 'D' || it == 'I' }
            else -> false
        }
    }

    /** Whether [v] is a BigInt as far as its operation says, one of operands of which one is ([depth] deep): a guess, too. */
    fun likelyBigInt(v: Value, depth: Int = 0): Boolean = when {
        v is Const -> v.value is JSBigInt
        v !is Inst || depth > 6 -> false
        else -> when (v.op) {
            DIRECT -> Direct.entries[v.a].id.let { it == Direct.BIG_INT || it == Direct.AS_INT_N || it == Direct.AS_UINT_N }
            Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SAR -> likelyBigInt(v.inputs[0], depth + 1) || likelyBigInt(v.inputs[1], depth + 1)
            Op.ADD -> likelyBigInt(v.inputs[0], depth + 1) && likelyBigInt(v.inputs[1], depth + 1)
            Op.INC, Op.DEC, Op.NEG, Op.BNOT, Op.TO_NUMERIC -> likelyBigInt(v.inputs[0], depth + 1)
            else -> false
        }
    }

    /** Whether [v] is a BigInt by what its operation does, whatever sorts its operands are of ([depth] deep; a phi is not asked). */
    fun isBigInt(v: Value, depth: Int = 0): Boolean = when {
        v is Const -> v.value is JSBigInt
        v !is Inst || depth > 6 -> false
        else -> when (v.op) {
            BIG_BOX, HELD_BIG -> true
            ELEM_LOAD -> ElemForm.isBigInt(v.a)
            DIRECT -> Direct.entries[v.a].id.let { it == Direct.BIG_INT || it == Direct.AS_INT_N || it == Direct.AS_UINT_N }
            // (with a BigInt: one, or an error)
            Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SAR -> isBigInt(v.inputs[0], depth + 1) || isBigInt(v.inputs[1], depth + 1)
            Op.ADD -> isBigInt(v.inputs[0], depth + 1) && isBigInt(v.inputs[1], depth + 1)
            Op.INC, Op.DEC, Op.NEG, Op.BNOT, Op.TO_NUMERIC -> isBigInt(v.inputs[0], depth + 1)
            else -> false
        }
    }

    /** Whether [v] is an object a construction made. */
    fun constructed(v: Value?): Boolean = v is Inst && (v.op == NEW_THIS || v.op == NEW_INSTANCE || v.op == CONSTRUCT_RESULT)

    /** The name of a JavaScript operation: the bytecode's, the builder's, or the core's. */
    fun name(op: Int): String = when (op) {
        PARAM -> "Param"
        CHECK_TDZ -> "CheckTdz"
        INLINE_THIS -> "InlineThis"
        CLOSURE_ENV -> "ClosureEnv"
        CHECK_NUMBER -> "CheckNumber"
        CHECK_INT32 -> "CheckInt32"
        LOAD_SLOT -> "LoadSlot"
        STORE_SLOT -> "StoreSlot"
        SLOT_CELL -> "SlotCell"
        NUMBER_STRING -> "NumberString"
        DIRECT -> "Direct"
        ARRAY_LITERAL -> "ArrayLiteral"
        PLAIN_ITERATION -> "PlainIteration"
        PLAIN_ITERABLE -> "PlainIterable"
        ARRAY_ITEM -> "ArrayItem"
        ARRAY_OF -> "ArrayOf"
        CALL_LIST -> "CallList"
        CHECK_FUNCTION -> "CheckFunction"
        CHECK_BOUND -> "CheckBound"
        BOUND_PART -> "BoundPart"
        ARGS_ARRAY -> "ArgsArray"
        ARGS_COUNT -> "ArgsCount"
        ARGS_ITEM -> "ArgsItem"
        CHECK_ARGS -> "CheckArgs"
        LOAD_SLOTS -> "LoadSlots"
        STORE_SLOTS -> "StoreSlots"
        FRAME_ENV -> "FrameEnv"
        NEW_ENV -> "NewEnv"
        COPY_ENV -> "CopyEnv"
        ENV_PARENT -> "EnvParent"
        HELD_ENV -> "HeldEnv"
        HELD_CLOSURE -> "HeldClosure"
        STAND_IN -> "StandIn"
        ARRAY_REST -> "ArrayRest"
        HELD_ITERATOR -> "HeldIterator"
        HELD_ENTRY -> "HeldEntry"
        CLOSE_STRING -> "CloseString"
        ITER_FUNCTION -> "IterFunction"
        ITER_OBJECT -> "IterObject"
        ARRAY_PROTO -> "ArrayProto"
        ONE_OF -> "OneOf"
        BIG_BITS -> "BigBits"
        REGEXP_PROTO -> "RegExpProto"
        HELD_REGEXP -> "HeldRegExp"
        BIG_INT -> "BigOfInt"
        BIG_OP -> "BigOp"
        BIG_BOX -> "BigBox"
        BIG_COMPARE -> "BigCompare"
        BIG_NUMBER -> "BigNumber"
        ELEM_ABSENT -> "ElemAbsent"
        ELEM_PRESENT -> "ElemPresent"
        ELEM_IN -> "ElemIn"
        ELEM_NEXT -> "ElemNext"
        HELD_BIG -> "HeldBig"
        ARRAY_STEP -> "ArrayStep"
        NEXT_INDEX -> "NextIndex"
        DENSE_LEN -> "DenseLen"
        ELEM_NUMS -> "ElemNums"
        APPENDABLE -> "Appendable"
        ARRAY_END -> "ArrayEnd"
        CHECK_WAY -> "CheckWay"
        CHECK_IS -> "CheckIs"
        ENV_LOAD -> "EnvLoad"
        ACCESSOR -> "Accessor"
        PRIVATE_METHOD -> "PrivateMethod"
        CELL_LOAD -> "CellLoad"
        CELL_STORE -> "CellStore"
        LOAD_GLOBAL_LEX -> "LoadGlobalLex"
        GLOBAL_BINDING -> "GlobalBinding"
        STORE_GLOBAL_LEX -> "StoreGlobalLex"
        GLOBAL_OBJECT -> "GlobalObject"
        CHECK_EPOCH -> "CheckEpoch"
        CHECK_INTRINSIC -> "CheckIntrinsic"
        MATH -> "Math"
        ADD_SLOT -> "AddSlot"
        LENGTH -> "Length"
        NEW_THIS -> "NewThis"
        CTOR_PROTO -> "CtorProto"
        CHECK_SHAPE -> "CheckShape"
        CHECK_CHAIN -> "CheckChain"
        CHECK_PLAN -> "CheckPlan"
        NEW_INSTANCE -> "NewInstance"
        DATA -> "Data"
        HELD_OBJECT -> "HeldObject"
        INSTANCE_OF -> "InstanceOf"
        CHECK_CLASS -> "CheckClass"
        OBJECT_PROTO -> "ObjectProto"
        CHECK_ABSENT -> "CheckAbsent"
        CONSTRUCT_RESULT -> "ConstructResult"
        PART -> "Part"
        CHAR_CODE -> "CharCode"
        AWAIT_VALUE -> "AwaitValue"
        AWAIT_RESUMED -> "AwaitResumed"
        YSTAR_DONE -> "YStarDone"
        YSTAR_VALUE -> "YStarValue"
        YSTAR_MODE -> "YStarMode"
        DISPOSE_MORE -> "DisposeMore"
        DISPOSE_AWAIT_VALUE -> "DisposeAwaitValue"
        HOST_METHOD -> "HostMethod"
        HOST_CALL -> "HostCall"
        HOST_GET -> "HostGet"
        ADD_SLOTS -> "AddSlots"
        PREDICATE -> "Predicate"
        CHECK_STRING -> "CheckString"
        STRING_SLOT -> "StringSlot"
        CHAR_AT -> "CharAt"
        BUILTIN -> "Builtin"
        HELD_NUMBER -> "HeldNumber"
        HELD_CHAR -> "HeldChar"
        HOSTED_ENTER -> "HostedEnter"
        TYPEOF_IS -> "TypeofIs"
        CHECK_UNINIT -> "CheckUninit"
        DERIVED_RESULT -> "DerivedResult"
        CLOSURE_HOME -> "ClosureHome"
        ELEM_OBJ -> "ElemObj"
        ELEM_DATA -> "ElemData"
        ELEM_LEN -> "ElemLen"
        ELEM_OFF -> "ElemOff"
        ELEM_LOAD -> "ElemLoad"
        ELEM_STORE -> "ElemStore"
        ELEM_KEY -> "ElemKey"
        TYPED_LENGTH -> "TypedLength"
        else -> if (op in 0 until Op.COUNT) Op.names[op] else Ir.name(op)
    }
}
