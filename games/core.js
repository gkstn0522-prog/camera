// 게임들이 같이 쓰는 시선 엔진.
// '너 어디 보냐?'(../gaze/)에서 한 보정을 그대로 불러와서 씁니다. 계산은 gaze/index.html과 같아요.
import {FaceLandmarker, FilesetResolver} from '../gaze/lib/vision_bundle.mjs';
import {Cam, IN_APP, chromeUrl} from '../gaze/cam.js';
export {IN_APP, chromeUrl};

export const NATIVE = !!window.GazeNative; // 안드로이드 앱 안에서 열렸는지
const MODEL_KEY = 'gazeModel_' + (NATIVE ? 'app' : 'web');

/* 사람별 보정(프리셋): gaze/index.html에서 만든 목록을 같이 써요 */
const PROF_KEY = 'gazeProfiles_' + (NATIVE ? 'app' : 'web');
export function profiles(){
  try{
    const P = JSON.parse(localStorage.getItem(PROF_KEY) || 'null');
    if (P && Array.isArray(P.list)) return {active:P.active, list:P.list.map(p => ({id:p.id, name:p.name, has:!!(p.model && p.model.mu)}))};
  }catch(e){}
  return {active:null, list:[]};
}
export function useProfile(id){
  try{
    const P = JSON.parse(localStorage.getItem(PROF_KEY) || 'null');
    const p = P?.list?.find(x => x.id === id); if (!p || !p.model) return false;
    P.active = id; localStorage.setItem(PROF_KEY, JSON.stringify(P));
    localStorage.setItem(MODEL_KEY, JSON.stringify(p.model));
    if (NATIVE) try{ GazeNative.saveModel(JSON.stringify(p.model)) }catch(e){}
    return true;
  }catch(e){ return false }
}

export function loadModel(){
  try{
    const m = JSON.parse(localStorage.getItem(MODEL_KEY) || 'null');
    if (!m || !m.mu || !m.wx) return null;
    if ((m.w > m.h) !== (innerWidth > innerHeight)) return null;
    return m;
  }catch(e){ return null }
}

/* ---------- 예측 (gaze/index.html과 같은 계산) ---------- */
const dot = (w,z) => w.reduce((a,wi,i)=>a+wi*z[i],0);
function expand(v){ const ex=(v[0]+v[3])/2, ey=(v[1]+v[4])/2; return [...v, ex*ex, ey*ey, ex*ey] }
function rawPred(m,v){ const z=[1,...v.map((x,i)=>Math.max(-5,Math.min(5,(x-m.mu[i])/m.sd[i])))]; return [dot(m.wx,z), dot(m.wy,z)] }
const DROP = new Set([18,21]);
function faceDist(v){ const tz=Math.abs(v[18]*10); return tz>5 ? tz : 2.1/Math.max(v[21],1e-3) }
function feat(v){ const ex=(v[0]+v[3])/2, ey=(v[1]+v[4])/2; return [...v.filter((_,i)=>!DROP.has(i)), ex*ex, ey*ey, ex*ey] }
const distK = (m,v) => Math.max(.6, Math.min(1.6, faceDist(v)/m.d0));
function applyCorr(m,p){
  if (!m.corr || !m.corr.length) return p;
  let sw=0,cx=0,cy=0;
  for (const [px,py,rx,ry] of m.corr){ const w=1/((p[0]-px)**2+(p[1]-py)**2+0.01); sw+=w; cx+=w*rx; cy+=w*ry }
  return [p[0]+cx/sw, p[1]+cy/sw];
}
/** 화면 비율 좌표(0~1)로 돌려줘요 */
export function predict(model, v){
  const b = model.bias || [0,0];
  if (model.v2){
    const p = applyCorr(model, rawPred(model, feat(v))), k = distK(model, v);
    return [.5+(p[0]-.5)*k+b[0], .5+(p[1]-.5)*k+b[1]];
  }
  const p = applyCorr(model, rawPred(model, model.quad ? expand(v) : v));
  return [p[0]+b[0], p[1]+b[1]];
}

export class OneEuro{
  constructor(minCut=0.9,beta=0.004,dCut=1){Object.assign(this,{minCut,beta,dCut,x:null,dx:0,t:0})}
  f(x,t){
    if (this.x===null){this.x=x;this.t=t;return x}
    const dt=Math.max((t-this.t)/1000,1e-3); this.t=t;
    const a=c=>1/(1+1/(2*Math.PI*c*dt));
    this.dx+=a(this.dCut)*((x-this.x)/dt-this.dx);
    this.x+=a(this.minCut+this.beta*Math.abs(this.dx))*(x-this.x);
    return this.x;
  }
  reset(){this.x=null;this.dx=0}
}

/* ---------- 카메라 + 얼굴 인식 ---------- */
const video = document.createElement('video');
video.playsInline = true; video.muted = true; video.autoplay = true;
video.setAttribute('playsinline','');
Object.assign(video.style, {position:'fixed', left:'0', top:'0', width:'2px', height:'2px', opacity:'0', pointerEvents:'none'});

function extract(r){
  if (!r.faceLandmarks || !r.faceLandmarks.length) return {face:false};
  const L = r.faceLandmarks[0], asp = video.videoWidth / video.videoHeight || 4/3;
  const P = i => [L[i].x*asp, L[i].y];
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
  const v = [R.x, R.y, R.open, Lf.x, Lf.y, Lf.open,
    bs.eyeLookUpLeft||0, bs.eyeLookDownLeft||0, bs.eyeLookInLeft||0, bs.eyeLookOutLeft||0,
    bs.eyeLookUpRight||0, bs.eyeLookDownRight||0, bs.eyeLookInRight||0, bs.eyeLookOutRight||0,
    ...head, nose[0], nose[1], (R.w+Lf.w)/2];
  const bl = bs.eyeBlinkLeft||0, br = bs.eyeBlinkRight||0;
  return {face:true, v, bl, br, blink:(bl+br)/2};
}

/**
 * 카메라를 켜고, 프레임마다 onFrame({face, v, bl, br, blink}, now)를 불러요.
 * 브라우저에서는 MediaPipe, 안드로이드 앱에서는 앱이 보내주는 값을 써요.
 */
export async function startGaze(onFrame, onStatus = () => {}){
  if (NATIVE){
    window.__gazeFrame = f => onFrame(f, performance.now());
    window.__gazeCamError = msg => alert(msg || '카메라를 켤 수 없어요.');
    GazeNative.startCamera();
    return;
  }
  document.body.appendChild(video);
  const files = await FilesetResolver.forVisionTasks(new URL('../gaze/lib/wasm', import.meta.url).href);
  const opts = d => ({baseOptions:{modelAssetPath:new URL('../gaze/models/face_landmarker.task', import.meta.url).href, delegate:d},
    runningMode:'VIDEO', numFaces:1, outputFaceBlendshapes:true, outputFacialTransformationMatrixes:true});
  let lm;
  try{ lm = await FaceLandmarker.createFromOptions(files, opts('GPU')) }
  catch(e){ lm = await FaceLandmarker.createFromOptions(files, opts('CPU')) }
  // 다른 앱·탭에 갔다 오면 카메라가 멈춰요: Cam이 알아서 다시 켜요
  const cam = new Cam(video, {onStatus});
  await cam.start();
  let last = 0, errs = 0;
  (function loop(){
    requestAnimationFrame(loop);
    if (!cam.ok) return;
    const now = performance.now();
    if (now - last < 30) return;
    last = now;
    let f;
    try{ f = extract(lm.detectForVideo(video, now)); errs = 0 }
    catch(e){
      if (++errs > 10){ errs = -1e9; FaceLandmarker.createFromOptions(files, opts('CPU')).then(x => { lm = x; errs = 0 }) }
      return;
    }
    onFrame(f, now);
  })();
}
