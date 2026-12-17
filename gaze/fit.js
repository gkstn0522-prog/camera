/* 시선 계산 공용 모듈: 얼굴 특징 뽑기 + 보정(학습) + 예측.
   '너 어디 보냐?'(gaze/)와 게임들(games/)이 같이 써요. 안드로이드 앱의 GazeEngine.kt·GazeModel.kt도 같은 계산이에요. */

export const NV = 28; // 특징 개수 (옛 보정은 22개)

/* ---------- 얼굴에서 특징 뽑기 ---------- */
const sub = (a,b) => [a[0]-b[0], a[1]-b[1], a[2]-b[2]];
const dot3 = (a,b) => a[0]*b[0]+a[1]*b[1]+a[2]*b[2];
const norm = a => { const l=Math.hypot(a[0],a[1],a[2])||1e-9; return [a[0]/l,a[1]/l,a[2]/l] };
const cross = (a,b) => [a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0]];
const fin = x => Number.isFinite(x) ? x : 0;

/* 얼굴 자체의 방향(가로축=두 눈꼬리, 세로축=이마→턱)을 3D로 구해요 */
export function headFrame(P3){
  const x = norm(sub(P3(263), P3(33)));
  let d = sub(P3(152), P3(10)); const k = dot3(d, x);
  const y = norm([d[0]-k*x[0], d[1]-k*x[1], d[2]-k*x[2]]);
  return {x, y, z: cross(x, y)};
}

export function featuresFromResult(r, asp){
  if (!r.faceLandmarks || !r.faceLandmarks.length) return {face:false};
  const L = r.faceLandmarks[0];
  const P = i => [L[i].x*asp, L[i].y];
  const P3 = i => [L[i].x*asp, L[i].y, (L[i].z||0)*asp];
  function eye(ir,a,b,t,d){
    const A=P(a),B=P(b),I=P(ir),T=P(t),D=P(d);
    const ux=B[0]-A[0], uy=B[1]-A[1], w=Math.hypot(ux,uy)||1e-6, nx=-uy/w, ny=ux/w;
    const rx=I[0]-(A[0]+B[0])/2, ry=I[1]-(A[1]+B[1])/2;
    return {x:(rx*ux+ry*uy)/(w*w), y:(rx*nx+ry*ny)/w, open:Math.hypot(T[0]-D[0],T[1]-D[1])/w, w};
  }
  const R = eye(468,33,133,159,145), Lf = eye(473,362,263,386,374);
  const bs = {};
  if (r.faceBlendshapes?.[0]) for (const c of r.faceBlendshapes[0].categories) bs[c.categoryName] = c.score;
  const m = r.facialTransformationMatrixes?.[0]?.data;
  const head = m ? [m[8], m[9], m[12]/10, m[13]/10, m[14]/10] : [0,0,0,0,0];
  const nose = P(1);
  // 고개를 돌려도 덜 흔들리게: 눈동자 위치를 '얼굴 기준 축'으로 다시 재요
  const hf = headFrame(P3);
  const he = (ir,a,b) => { const A=P3(a), B=P3(b), I=P3(ir), w=Math.hypot(...sub(B,A))||1e-6;
    const r=sub(I, [(A[0]+B[0])/2, (A[1]+B[1])/2, (A[2]+B[2])/2]); return [dot3(r,hf.x)/w, dot3(r,hf.y)/w] };
  const v = [R.x, R.y, R.open, Lf.x, Lf.y, Lf.open,
    bs.eyeLookUpLeft||0, bs.eyeLookDownLeft||0, bs.eyeLookInLeft||0, bs.eyeLookOutLeft||0,
    bs.eyeLookUpRight||0, bs.eyeLookDownRight||0, bs.eyeLookInRight||0, bs.eyeLookOutRight||0,
    ...head, nose[0], nose[1], (R.w+Lf.w)/2,
    ...he(468,33,133), ...he(473,362,263), hf.z[0], hf.z[1]].map(fin);
  // 고개를 좌우로 돌린 각도(대략, 도)
  const EA=P(33), EB=P(263), ux=EB[0]-EA[0], uy=EB[1]-EA[1], span2=ux*ux+uy*uy||1e-6;
  const yp=((nose[0]-(EA[0]+EB[0])/2)*ux+(nose[1]-(EA[1]+EB[1])/2)*uy)/span2;
  const yaw=Math.asin(Math.max(-1,Math.min(1,yp/0.3)))*180/Math.PI;
  const bl=bs.eyeBlinkLeft||0, br=bs.eyeBlinkRight||0;
  return {face:true, v, yaw, bl, br, blink:(bl+br)/2, eyeW:(R.w+Lf.w)/2, cx:L[1].x, cy:L[1].y};
}

/* ---------- 예측 ---------- */
const dot = (w,z) => { let a=0; for (let i=0;i<w.length;i++) a+=w[i]*z[i]; return a };
function expand(v){ const ex=(v[0]+v[3])/2, ey=(v[1]+v[4])/2; return [...v, ex*ex, ey*ey, ex*ey] }
// z값을 ±5로 묶어서, 보정 때 거의 안 변하던 값이 튀어도 결과가 날아가지 않게 해요
export function rawPred(m,v){ const z=[1,...v.map((x,i)=>Math.max(-5,Math.min(5,(x-m.mu[i])/m.sd[i])))]; return [dot(m.wx,z), dot(m.wy,z)] }
/* 거리 보정: 멀리 있으면 같은 곳을 봐도 눈이 덜 돌아가요.
   '앞뒤 거리'와 '눈 크기'는 학습에서 빼고, 거리 비율만큼 결과를 늘이거나 줄여요. */
const DROP = new Set([18,21]);
export function faceDist(v){ const tz=Math.abs(v[18]*10); return tz>5 ? tz : 2.1/Math.max(v[21],1e-3) } // 대략 cm
export function feat(v, nv=22){ const u=v.slice(0,nv), ex=(u[0]+u[3])/2, ey=(u[1]+u[4])/2; return [...u.filter((_,i)=>!DROP.has(i)), ex*ex, ey*ey, ex*ey] }
const distK = (m,v) => Math.max(.6, Math.min(1.6, faceDist(v)/m.d0));
function applyCorr(m,p){
  if (!m.corr||!m.corr.length) return p;
  let sw=0,cx=0,cy=0;
  for (const [px,py,rx,ry] of m.corr){ const w=1/((p[0]-px)**2+(p[1]-py)**2+0.01); sw+=w; cx+=w*rx; cy+=w*ry }
  return [p[0]+cx/sw, p[1]+cy/sw];
}
/** 화면 비율 좌표(0~1)로 돌려줘요 */
export function predict(m, v){
  const b = m.bias || [0,0];
  if (m.v2){
    const p = applyCorr(m, rawPred(m, feat(v, m.nv||22))), k = distK(m, v);
    return [.5+(p[0]-.5)*k+b[0], .5+(p[1]-.5)*k+b[1]];
  }
  const u = v.slice(0,22), p = applyCorr(m, rawPred(m, m.quad ? expand(u) : u));
  return [p[0]+b[0], p[1]+b[1]];
}

/* ---------- 학습: 릿지 회귀 ----------
   표본: {v, x, y, pt, w}
   pt = 회차*1000 + 점 번호 (0~49 고정점, 50~99 따라가기, 100~ 다른 거리), 음수 = 쓰면서 배운 표본 */
const local = pt => pt % 1000;
function solve(A, cols){ // 가우스 소거 (오른쪽 항 여러 개)
  const n=A.length, k=cols.length, M=A.map((r,i)=>[...r, ...cols.map(c=>c[i])]);
  for (let c=0;c<n;c++){
    let p=c; for (let r=c+1;r<n;r++) if (Math.abs(M[r][c])>Math.abs(M[p][c])) p=r;
    [M[c],M[p]]=[M[p],M[c]];
    const d=M[c][c]||1e-9;
    for (let r=0;r<n;r++){ if (r===c) continue; const f=M[r][c]/d; if (!f) continue; for (let j=c;j<n+k;j++) M[r][j]-=f*M[c][j] }
  }
  return cols.map((_,q)=>M.map((r,i)=>r[n+q]/(r[i]||1e-9)));
}
function fitCore(raw, ar){
  const d=raw[0].v.length, N=raw.length, mu=new Array(d).fill(0), sd=new Array(d).fill(0);
  for (const s of raw) for (let i=0;i<d;i++) mu[i]+=s.v[i]/N;
  for (const s of raw) for (let i=0;i<d;i++) sd[i]+=(s.v[i]-mu[i])**2/N;
  for (let i=0;i<d;i++) sd[i]=Math.sqrt(sd[i])>1e-6?Math.sqrt(sd[i]):1;
  const D=d+1;
  // 점(묶음)마다 행렬을 미리 쌓아 두면, '한 점 빼고 맞혀 보기'를 아주 빨리 할 수 있어요
  const groups=new Map(), mk=()=>({G:Array.from({length:D},()=>new Array(D).fill(0)), bx:new Array(D).fill(0), by:new Array(D).fill(0), zs:new Array(D).fill(0), tx:0, ty:0, W:0, n:0});
  const tot=mk();
  for (const s of raw){
    const z=[1]; for (let i=0;i<d;i++) z.push((s.v[i]-mu[i])/sd[i]);
    const w=s.w||1, key=s.pt<0?-1:s.pt;
    if (!groups.has(key)) groups.set(key, mk());
    for (const g of [groups.get(key), tot]){
      for (let i=0;i<D;i++){ const wz=w*z[i]; g.bx[i]+=wz*s.x; g.by[i]+=wz*s.y; g.zs[i]+=wz; const Gi=g.G[i]; for (let j=i;j<D;j++) Gi[j]+=wz*z[j] }
      g.tx+=w*s.x; g.ty+=w*s.y; g.W+=w; g.n++;
    }
  }
  const full=g=>{ for (let i=0;i<D;i++) for (let j=0;j<i;j++) g.G[i][j]=g.G[j][i] };
  full(tot); for (const g of groups.values()) full(g);
  const solveLam=(skip,lam)=>{
    const A=tot.G.map((r,i)=>r.map((x,j)=>x-(skip?skip.G[i][j]:0)+(i===j&&i>0?lam:0)));
    const bx=tot.bx.map((x,i)=>x-(skip?skip.bx[i]:0)), by=tot.by.map((x,i)=>x-(skip?skip.by[i]:0));
    const [wx,wy]=solve(A,[bx,by]); return {wx,wy};
  };
  let best=null;
  for (const lam of [0.3,1,3,10,30,100,300]){ // 점 하나씩 빼고 맞혀 보며 가장 잘 맞는 강도 고르기
    let err=0, n=0;
    for (const [key,g] of groups){
      if (key<0 || tot.n-g.n<20) continue;
      const w=solveLam(g,lam), zb=g.zs.map(x=>x/g.W);
      err+=Math.hypot((dot(w.wx,zb)-g.tx/g.W)*ar, dot(w.wy,zb)-g.ty/g.W); n++;
    }
    err/=Math.max(n,1);
    if (!best||err<best.err) best={lam,err};
  }
  return {mu, sd, ...solveLam(null,best.lam), err:best.err, lam:best.lam};
}
/** 표본으로 보정 모델을 만들어요. ar = 화면 가로/세로 */
export function fit(raw0, ar){
  const ds=raw0.map(s=>faceDist(s.v)).sort((a,b)=>a-b), d0=ds[ds.length>>1];
  const nv=Math.min(...raw0.map(s=>s.v.length));
  // 목표 위치를 '보정 기준 거리'로 맞춰 놓고 배워요
  let raw=raw0.map(s=>{const k=d0/faceDist(s.v);return {...s,v:feat(s.v,nv),x:.5+(s.x-.5)*k,y:.5+(s.y-.5)*k}});
  let m=fitCore(raw, ar);
  // 눈 깜빡임·딴 데 본 순간처럼 튀는 표본을 빼고 다시 맞춰요
  const errs=raw.map(s=>{const p=rawPred(m,s.v);return Math.hypot(p[0]-s.x,p[1]-s.y)});
  const med=[...errs].sort((a,b)=>a-b)[errs.length>>1];
  const kept=raw.filter((s,i)=>errs[i]<=Math.max(2.5*med,0.03));
  if (kept.length>raw.length*0.6){ raw=kept; m=fitCore(raw, ar) }
  // 고정점마다 남은 오차를 기억했다가 근처에서 덜어내요
  m.corr=[...new Set(raw.map(s=>s.pt))].filter(pt=>pt>=0&&(local(pt)<50||local(pt)>=100)).map(pt=>{
    const ss=raw.filter(s=>s.pt===pt); let px=0,py=0,tx=0,ty=0;
    for (const s of ss){ const p=rawPred(m,s.v); px+=p[0]/ss.length; py+=p[1]/ss.length; tx+=s.x/ss.length; ty+=s.y/ss.length }
    return [px,py,tx-px,ty-py];
  });
  m.v2=true; m.nv=nv; m.d0=d0; m.bias=[0,0];
  return m;
}

/* ---------- 표본 저장 (사람별) ---------- */
const r4 = x => +(+x).toPrecision(4);
export const packSamples = S => S.map(s=>[s.pt, r4(s.x), r4(s.y), s.w||1, ...s.v.map(r4)]);
export const unpackSamples = A => (A||[]).map(a=>({pt:a[0], x:a[1], y:a[2], w:a[3], v:a.slice(4)}));
export function thin(S, max){ if (S.length<=max) return S; const k=S.length/max; return Array.from({length:max},(_,i)=>S[Math.floor(i*k)]) }

/* ---------- 쓰면서 배우기 ----------
   탭한 곳·맞힌 적처럼 '거기를 보고 있었을' 순간을 조금씩 더 배워요.
   p = 사람 정보({model, samples, learned}), 바뀐 모델을 돌려줘요(3개 모일 때마다). */
export const IMP_W = 6, IMP_MAX = 60;
export function learnImplicit(p, v, tx, ty, ar){
  const m=p?.model; if (!m || !m.nv || m.nv!==v.length || !p.samples) return null;
  let S=unpackSamples(p.samples);
  if (S.filter(s=>s.pt>=0).length<150) return null;
  const b=m.bias||[0,0];
  S.push({pt:-1, x:tx-b[0], y:ty-b[1], w:IMP_W, v});
  const imp=S.filter(s=>s.pt<0); if (imp.length>IMP_MAX){ const drop=imp[0]; S=S.filter(s=>s!==drop) }
  p.samples=packSamples(S); p.learned=(p.learned||0)+1;
  if (p.learned%3) return null;
  const n=fit(S, ar);
  Object.assign(n, {bias:m.bias||[0,0], yaw0:m.yaw0??null, w:m.w, h:m.h});
  p.model=n;
  return n;
}
/* 최근 프레임 특징의 평균 (from~to ms) */
export function meanV(hist, from, to){
  const f=hist.filter(h=>h[0]>=from&&h[0]<=to); if (f.length<3) return null;
  const v=new Array(f[0][1].length).fill(0);
  for (const [,x] of f) for (let i=0;i<v.length;i++) v[i]+=x[i]/f.length;
  return v;
}
