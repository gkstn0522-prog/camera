/* 웹 카메라를 안정적으로 켜고, 꺼지면 다시 켜요.
   휴대폰 브라우저는 다른 앱·탭으로 갔다 오거나 화면이 꺼지면 카메라를 멈춰요.
   그대로 두면 '카메라가 꺼졌다'는 상태가 되기 때문에, 돌아오면 자동으로 다시 켜요. */

const UA = navigator.userAgent;
export const IN_APP = /KAKAOTALK|NAVER\(inapp|Instagram|FBAN|FBAV|FB_IAB|Line\/|DaumApps|everytimeApp|BAND\/|Whale\/.*inapp/i.test(UA);

/* 카카오톡 등 앱 안 브라우저에서 크롬으로 여는 주소 (안드로이드) */
export function chromeUrl(){
  if (!/Android/i.test(UA)) return null;
  const u = location.href.replace(/^https?:\/\//, '');
  return `intent://${u}#Intent;scheme=https;package=com.android.chrome;end`;
}

export function camErrorText(e){
  const n = e?.name || '';
  if (!window.isSecureContext) return 'https 주소로 열어야 카메라가 켜져요.';
  if (!navigator.mediaDevices?.getUserMedia)
    return IN_APP ? '카카오톡·인스타 같은 앱 안의 브라우저에서는 카메라가 안 돼요. 크롬으로 열어 주세요.'
                  : '이 브라우저에서는 카메라를 쓸 수 없어요. 크롬으로 열어 주세요.';
  if (n === 'NotAllowedError' || n === 'SecurityError' || n === 'PermissionDeniedError')
    return '카메라 권한이 꺼져 있어요. 주소창 왼쪽 아이콘(🔒/⚙) → 권한 → 카메라를 "허용"으로 바꾸고 새로고침해 주세요.';
  if (n === 'NotReadableError' || n === 'TrackStartError' || n === 'AbortError')
    return '다른 앱이나 다른 탭이 카메라를 쓰고 있어요. 카메라 앱·영상통화·이 사이트의 다른 탭을 닫고 다시 눌러 주세요.';
  if (n === 'NotFoundError' || n === 'DevicesNotFoundError' || n === 'OverconstrainedError')
    return '전면 카메라를 찾지 못했어요.';
  return '카메라를 켤 수 없어요. 새로고침해 보세요.' + (n ? ` (${n})` : '');
}

const TRIES = [
  {facingMode:'user', width:{ideal:640}, height:{ideal:480}},
  {facingMode:'user'},
  true,
];

/**
 * new Cam(video, {onStatus(text, kind)})
 *  - start(): 카메라 켜기 (실패하면 오류를 던져요, e.message는 사용자용 문구)
 *  - 켜진 뒤에는 화면을 떠나면 카메라를 놓아주고, 돌아오면 다시 켜요.
 *  - 영상이 2.5초 넘게 멈춰 있으면 다시 켜요.
 */
export class Cam{
  constructor(video, opt = {}){
    this.video = video; this.onStatus = opt.onStatus || (() => {});
    this.stream = null; this.wanted = false; this.busy = false; this.fails = 0;
    this.lastT = -1; this.stillSince = 0;
    document.addEventListener('visibilitychange', () => {
      if (!this.wanted) return;
      if (document.hidden) this.release();      // 다른 탭·앱이 카메라를 쓸 수 있게 놓아줘요
      else this.restart('돌아왔어요');
    });
    addEventListener('pagehide', () => this.release()); // 다음 화면(게임 등)이 바로 카메라를 쓸 수 있게
    addEventListener('pageshow', e => { if (e.persisted && this.wanted) this.restart('돌아왔어요') });
    setInterval(() => this.watch(), 1000);
  }
  get ok(){ return !!this.stream && this.video.readyState >= 2 && !!this.video.videoWidth }

  async open(){
    if (!navigator.mediaDevices?.getUserMedia || !window.isSecureContext) throw new Error(camErrorText(null));
    let last = null;
    for (const v of TRIES){
      for (let attempt = 0; attempt < 2; attempt++){
        try{ return await navigator.mediaDevices.getUserMedia({video:v, audio:false}) }
        catch(e){
          last = e;
          if (e.name === 'NotAllowedError' || e.name === 'SecurityError') throw Object.assign(new Error(camErrorText(e)), {name:e.name});
          // 바로 전 화면이 아직 카메라를 놓지 않았을 수 있어요: 잠깐 기다렸다 한 번 더
          if (e.name === 'NotReadableError' || e.name === 'AbortError') await new Promise(r => setTimeout(r, 700));
          else break;
        }
      }
    }
    throw Object.assign(new Error(camErrorText(last)), {name:last?.name});
  }
  async start(){
    this.wanted = true;
    const s = await this.open();
    this.attach(s);
    return true;
  }
  attach(s){
    this.release();
    this.stream = s; this.fails = 0;
    const tr = s.getVideoTracks()[0];
    if (tr) tr.addEventListener('ended', () => { if (this.wanted && !document.hidden) this.restart('카메라가 꺼져서') });
    this.video.srcObject = s;
    this.video.play().catch(() => {});
    this.lastT = -1; this.stillSince = performance.now();
  }
  release(){
    if (this.stream) for (const t of this.stream.getTracks()) try{ t.stop() }catch(e){}
    this.stream = null;
  }
  stop(){ this.wanted = false; this.release() }
  async restart(why){
    if (this.busy || document.hidden) return;
    this.busy = true;
    try{
      const s = await this.open();
      this.attach(s);
      this.onStatus('📷 카메라를 다시 켰어요', 'ok');
    }catch(e){
      this.fails++;
      this.onStatus(e.message, 'err');
    }finally{ this.busy = false }
  }
  watch(){
    if (!this.wanted || document.hidden || this.busy) return;
    const now = performance.now();
    const tr = this.stream?.getVideoTracks()[0];
    if (!this.stream || !tr || tr.readyState === 'ended'){ if (this.fails < 5) this.restart('없어서'); return }
    if (this.video.paused) this.video.play().catch(() => {});
    const t = this.video.currentTime;
    if (t !== this.lastT){ this.lastT = t; this.stillSince = now; return }
    if (now - this.stillSince > 2500 && this.fails < 5){ this.stillSince = now; this.restart('멈춰서') }
  }
}
