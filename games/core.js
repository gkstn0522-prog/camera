// 게임들이 같이 쓰는 시선 엔진.
// '너 어디 보냐?'(../gaze/)에서 한 보정을 그대로 불러와서 씁니다. 계산은 gaze/index.html과 같아요.
import {FaceLandmarker, FilesetResolver} from '../gaze/lib/vision_bundle.mjs';
import {Cam, IN_APP, chromeUrl} from '../gaze/cam.js';
import {featuresFromResult, predict, learnImplicit, meanV} from '../gaze/fit.js';
export {predict, meanV};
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

/* ---------- 쓰면서 배우기 ----------
   게임에서 적을 맞힌 순간처럼 '거기를 보고 있었을' 때의 눈 특징을 배워요.
   바뀐 모델이 있으면 돌려줘요(몇 번 모일 때마다). */
export function learnAt(v, tx, ty){
  try{
    const P = JSON.parse(localStorage.getItem(PROF_KEY) || 'null');
    const p = P?.list?.find(x => x.id === P.active); if (!p) return null;
    const m = learnImplicit(p, v, tx, ty, innerWidth/innerHeight);
    if (m) p.model = Object.assign({}, m, {w:p.model.w||innerWidth, h:p.model.h||innerHeight});
    localStorage.setItem(PROF_KEY, JSON.stringify(P));
    if (!m) return null;
    const js = JSON.stringify(p.model);
    localStorage.setItem(MODEL_KEY, js);
    if (NATIVE) try{ GazeNative.saveModel(js) }catch(e){}
    return p.model;
  }catch(e){ return null }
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

function extract(r){ return featuresFromResult(r, video.videoWidth / video.videoHeight || 4/3) }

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
