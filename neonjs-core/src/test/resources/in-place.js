// Strings, builtins, comparisons and wrapping arithmetic compiled in place (InPlaceTest): warmed up, then given everything else.
var out = [];
function run(name,f){let r;try{r=f()}catch(e){r=e.name+':'+e.message}out.push(name+' '+(typeof r==='string'?JSON.stringify(r):Object.is(r,-0)?'-0':String(r)))}
function hash(s,n){let h=0;for(let i=0;i<n;i++)h=h*31+s.charCodeAt(i)|0;return h}
function hashM(a,n){let h=7;for(let i=0;i<n;i++)h=(h*31+a[i])|0;return h}
function hashS(a,n){let h=7;for(let i=0;i<n;i++)h=(a[i]-h*65535)|0;return h}
function count(s,c){let n=0;for(let i=0;i<s.length;i++)if(s[i]===c)n++;return n}
function at(s,i){return s[i]}
function chr(s,i){return s.charAt(i)}
function code(s,i){return s.charCodeAt(i)}
function upper(s){return s.toUpperCase()}
function eq(a,b){return a===b}function ne(a,b){return a!==b}function leq(a,b){return a==b}function lne(a,b){return a!=b}
function lt(a,b){return a<b}function ge(a,b){return a>=b}
function isNull(a){return a==null}function isU(a){return a===undefined}function notNull(a){return a!==null}
function push(a,v){return a.push(v)}
function mget(m,k){return m.get(k)}function mset(m,k,v){return m.set(k,v)}function mhas(m,k){return m.has(k)}function sadd(m,k){return m.add(k)}
function shas(m,k){return m.has(k)}
function swap(a,i,j){const t=a[i];if(t>a[j]){a[i]=a[j];a[j]=t}return a}
function walk(l){let n=0;while(l!==null){n+=l.v;l=l.next}return n}
const S='the quick brown fox éあ𝒳';let list=null;for(let i=0;i<20;i++)list={v:i,next:list};
const nums=[];for(let i=0;i<30;i++)nums.push(i*7919);
let z=0;
for(let k=0;k<4000;k++){
 const m=new Map(),st=new Set();
 z+=hash(S,S.length)+hashM(nums,30)+hashS(nums,30)+count(S,'o')+at(S,k%20).length+chr(S,k%20).length+code(S,k%20)+upper(S).length+walk(list);
 z+=eq('a'+k%3,'a1')+ne(k%2?'x':1,'x')+leq(k%2?'1':1,1)+lne(null,k%2?undefined:0)+lt(k%2?'a':'b','b')+ge('b',k%2?'a':'c')+isNull(k%2?null:S)+isU(k%2?undefined:S)+notNull(k%2?null:S);
 const a=[];push(a,k);push(a,'x');mset(m,k,a);mset(m,'k',1);z+=mhas(m,k)+mget(m,'k');sadd(st,k);z+=shas(st,k);swap([3,1,2],0,1);
}
out.push(z);
const big='x'.repeat(50)+S;
run('hash past end',()=>hash(S,S.length+3));run('hash rope',()=>{let r='';for(let i=0;i<40;i++)r+='q'+i;return hash(r,r.length)});
run('hash array',()=>hash({charCodeAt:i=>i%3?i:'7'},9));
run('hashM str',()=>hashM([123456,7891011,'5',9,1.5,NaN,undefined,-0],8));run('hashM obj',()=>hashM([2**31-1,2**31-1,{valueOf(){return 3}},'zz',4],5));
run('hashM big',()=>hashM([1,2,3n],3));run('hashS',()=>hashS([2**31-1,-5,'12',2**32,1e300],5));
run('hash mul str',()=>hashM([99999999,99999999,99999999,'1',2],5));
for(const i of [0,18,22,23,24,-1,1.5,-0,NaN,'0','length','x',undefined,null,2**32,1e300,true]){run('at '+String(i),()=>at(S,i));run('chr '+String(i),()=>chr(S,i));run('code '+String(i),()=>code(S,i))}
run('sym',()=>at(S,Symbol.iterator)===S[Symbol.iterator]);run('chr sym',()=>chr(S,Symbol()));run('chr big',()=>chr(S,1n));run('code valueOf',()=>code(S,{valueOf(){return 2}}));
run('at arr',()=>at(['p','q'],1));run('at obj',()=>at({1:'w'},1));run('at null',()=>at(null,1));run('at undefined',()=>at(undefined,0));run('at String',()=>at(new String('hey'),1));
run('chr arr',()=>chr(['p'],0));run('chr num',()=>chr(5,0));run('chr null',()=>chr(null,0));run('code String',()=>code(new String('hey'),1));
run('chr own',()=>chr({charAt:x=>'own'+x},4));run('upper arr',()=>upper(['p']));run('upper obj',()=>upper({toUpperCase(){return 'mine'}}));run('upper String',()=>upper(new String('hey')));
const nan=0/0,o={},vals=[0,-0,1,nan,'','1','a',null,undefined,true,false,o,{},1n,2n,Symbol.iterator,[1],'a'+'',2**31,new String('a')];
let bits='';for(const a of vals)for(const b of vals){bits+=+eq(a,b);bits+=+ne(a,b);bits+=+leq(a,b);bits+=+lne(a,b);for(const f of [lt,ge]){try{bits+=+f(a,b)}catch(e){bits+='T'}}}
for(const a of vals)bits+=[+isNull(a),+isU(a),+notNull(a)].join('');out.push(bits);
let l='';for(let i=0;i<30;i++)l+='ab';let r2='';for(let i=0;i<30;i++)r2+='ab';run('rope eq',()=>eq(l,r2)&&eq(r2,'ab'.repeat(30))&&!eq(l,r2+'c'));
run('order',()=>{const g=[];lt({valueOf(){g.push('l');return 1}},{valueOf(){g.push('r');return 2}});return g.join()});
run('push frozen',()=>push(Object.freeze([1]),2));run('push like',()=>{const x={length:3,push:Array.prototype.push};return push(x,'v')+x[3]+x.length});
run('push null',()=>push(null,1));run('push sealed len',()=>{const x=[1];Object.defineProperty(x,'length',{writable:false});return push(x,1)});
run('push sparse',()=>{const x=[];x[5000000]=1;return push(x,2)+':'+x.length});run('push proxy',()=>{const g=[];const p=new Proxy([],{set(t,k,v){g.push(String(k));t[k]=v;return true}});push(p,1);return g.join()});
run('push setter',()=>{let got;Object.defineProperty(Array.prototype,0,{set(v){got=v},configurable:true});try{push([],9)}finally{delete Array.prototype[0]}return got});
run('push holes',()=>{const x=[,1];delete x[1];return push(x,2)+':'+(1 in x)+x.length});
class A2 extends Array{};run('push sub',()=>push(new A2,1));
run('mget weak',()=>mget(new WeakMap([[o,5]]),o));run('mget obj',()=>mget({get:k=>k+1},1));run('mhas set',()=>mhas(new Set([1]),1));
run('shas map',()=>shas(new Map([[1,1]]),1));run('Set.has.call(map)',()=>{const x={has:Set.prototype.has};return shas(x,1)});run('mget num',()=>mget(4,1));
const mm=new Map([[1,1]]);mm.has=Set.prototype.has;run('set has on map',()=>shas(mm,1));const ss=new Set([1]);ss.has=Map.prototype.has;run('map has on set',()=>mhas(ss,1));
const s3=new Set;s3.add=Map.prototype.set;run('map set on set',()=>sadd(s3,1));const m3=new Map;m3.set=Set.prototype.add;run('set add on map',()=>mset(m3,1,2));
run('mset chain',()=>{const m=new Map;return mset(m,-0,1)===m&&Object.is([...m.keys()][0],0)&&mhas(m,0)});run('nan',()=>mget(mset(new Map,NaN,3),NaN));
run('swap',()=>JSON.stringify([swap([3,1],0,1),swap(['b','a'],0,1),swap([1.5,-0],0,1),swap([2,,1],0,1)]));
run('walk undefined',()=>walk({v:1,next:undefined}));
const oc=String.prototype.charCodeAt;String.prototype.charCodeAt=function(i){return 1};run('patched code',()=>hash(S,5)+':'+code(S,3));String.prototype.charCodeAt=oc;run('restored',()=>code(S,3));
const od=Object.getOwnPropertyDescriptor(String.prototype,'charAt');Object.defineProperty(String.prototype,'charAt',{get(){return ()=>'got'},configurable:true});run('getter charAt',()=>chr(S,3));Object.defineProperty(String.prototype,'charAt',od);
delete String.prototype.toUpperCase;run('deleted',()=>upper(S));
const op=Array.prototype.push;Array.prototype.push=function(){return 'no'};run('patched push',()=>push([],1));Array.prototype.push=op;
// low bits and characters held at exits
function mix(a,n){let h=1;for(let i=0;i<n;i++){h=(h<<5)-h+a[i]|0;h=(h*33-a[i]*17+5)^i}return h}
function mix2(a,n){let h=1,t=0;for(let i=0;i<n;i++){const p=h*65537;t=a[i];h=p+t+(t*3)|0}return h}
function mix3(a,b,n){let h=1;for(let i=0;i<n;i++){h=~(a[i]*4097+b[i])}return h}
function mix4(a,n){let h=1;for(let i=0;i<n;i++){const p=h*a[i];h=p+1|0}return h}
function mix5(a,u8,n){for(let i=0;i<n;i++)u8[i]=a[i]*7+3;return u8.join()}
function tok(s){let i=0,o='';for(;i<s.length;i++){const c=s[i];if(c>='0'&&c<='9')o+='d';else if(c==='"'||c==="'")o+='q';else if(c==' ')continue;else switch(c){case '+':o+='p';break;case '-':o+='m';break;case '\u3042':o+='J';break;default:o+='.'}}return o}
function tok2(s,n){let k=0;for(let i=0;i<n;i++){const c=s.charAt(i);if(c==='a')k++;else if(c!=='b')k+=10;if('c'==c)k+=100}return k}
function same(s,t,n){let k=0;for(let i=0;i<n;i++)if(s[i]===t[i])k++;return k}
function same2(s,t,n){let k=0;for(let i=0;i<n;i++)if(s.charAt(i)<t.charAt(i))k++;return k}
function hold(s,n,f){let r='';for(let i=0;i<n;i++){const c=s[i];if(c==='x')r+=f[i].k;if(c==='z')r='z'}return r}
function hold2(s,n,f){const g=[];for(let i=0;i<n;i++){const c=s[i];if(c==='x'){f[i].k;if(f[i].k===3)g.push(1)}else if(c==='y')g.push(2)}return g.length}
const fs=[];for(let i=0;i<9;i++)fs.push({k:i});const T='12 + "ab" - \'c\' あ 98z';z=0;
for(let k=0;k<4000;k++){z+=mix(nums,30)+mix2(nums,30)+mix3(nums,nums,30)+mix4(nums,3)+mix5(nums,new Uint8Array(30),30).length+tok(T).length+tok2('abcabc',6)+same('abcd','abxd',4)+same2('abcd','abxd',4)+hold('axbxay',6,fs).length+hold2('axyxay',6,fs)}
out.push(z);
const odd=[1,2**31-1,-(2**31),'7',{valueOf(){return 9}},1.5,NaN,undefined,null,-0,2**40,true,'x',[3]];
for(let i=0;i<odd.length;i++){const a=[2**31-1,2**31-1,-7,odd[i],2**31-1,3];run('mix '+i,()=>mix(a,6));run('mix2 '+i,()=>mix2(a,6));run('mix3 '+i,()=>mix3(nums,a,6)+':'+mix3(a,nums,6));run('mix4 '+i,()=>mix4(a,6));run('mix5 '+i,()=>mix5(a,new Uint8Array(6),6)+mix5(a,new Uint8ClampedArray(6),6)+mix5(a,new Float32Array(6),6))}
run('mix big',()=>mix([1,2n],2));run('mix2 big',()=>mix2([1,2n],2));
run('tok',()=>tok(T));run('tok arr',()=>tok(['1','ab','','+',5,null]));run('tok rope',()=>{let r='';for(let i=0;i<30;i++)r+=T;return tok(r)});run('tok patched',()=>tok({length:3,0:'1',1:'9x',2:'-'}));
run('tok2',()=>tok2('abcab',9));run('tok2 past',()=>tok2('',3));run('same past',()=>same('abc','abcd',6));run('same arr',()=>same(['ab','b'],'ab',3));run('same2 past',()=>same2('ab','abcd',4)+':'+same2('abcd','ab',4));
run('hold exit',()=>hold('xxx',3,[{k:'p'},{z:1,k:'q'},{get k(){return 'G'}}]));run('hold2 exit',()=>hold2('xxy',3,[{k:3},{z:1,k:3},{}]));run('hold past',()=>hold('xx',4,fs));
var done = out.join("\n");
