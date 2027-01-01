// Local renderer and protocol adapter. noVNC owns the RFB negotiation, security
// exchange, framebuffer and input. Optional login memory uses the local
// Android message port only, never the RFB transport or browser storage.
import RFB from '@novnc/novnc';
import {initLogging} from './node_modules/@novnc/novnc/core/util/logging.js';
import {encodings} from './node_modules/@novnc/novnc/core/encodings.js';
import {monitors, sameRect, descriptors, DisplayChoice, boundedPan} from './displays.mjs';
initLogging("none");

const el = id => document.getElementById(id);
let english=false;
function setLanguage(value) {
    if(session || closed)return;
    english=value==='en';
    document.documentElement.lang=english?'en':'zh-Hans';
    const label=(cn,en)=>english?en:cn;
    document.title=label('Mac 屏幕共享','Mac Screen Sharing');
    el('waiting').querySelector('h1').textContent=label('连接屏幕共享','Connecting to Screen Sharing');
    el('waiting').querySelector('p').textContent=label('正在与已配对的 Mac 建立连接…','Connecting to your paired Mac…');
    el('login').querySelector('h1').textContent=label('登录这台 Mac','Sign in to your Mac');
    el('login').querySelector('p').textContent=label('使用正在运行 Skydive 的本地 Mac 用户。凭据仅用于本次系统认证。','Use the Mac account running Skydive. Credentials are used only for this sign-in.');
    el('account').parentElement.firstChild.nodeValue=label('Mac 账户名称','Mac account name');
    el('pass').parentElement.firstChild.nodeValue=label('登录密码','Password');
    el('submit').textContent=label('登录 Mac','Sign In');
    if(english){
        el('rememberAccount').nextElementSibling.textContent='Remember account';
        el('savePassword').nextElementSibling.textContent='Save password';
        el('memory').querySelector('p').textContent='Encrypted on this phone only. Save your password to sign in to Screen Sharing with strong biometrics next time.';
        el('fillStored').textContent='Fill and press Return';
        el('fillHint').textContent='Tap the Mac password field and check the cursor before filling.';
    }
    el('keyboard').textContent=label('键盘','Keys');
    el('screen').textContent=label('切换屏幕','Display');
    el('scale').textContent=label('原尺寸','1:1');
    el('resume').textContent=label('切回高清','Resume HD');
    el('keys').setAttribute('aria-label',label('向当前 Mac 登录窗口键入','Type in the Mac sign-in window'));
    el('keys').placeholder=label('先轻点远端输入框','Select a Mac text field first');
    el('backspace').textContent=label('退格','Delete');
    el('enter').textContent=label('回车','Return');
    document.body.style.visibility='visible';
}

const ios=window.webkit?.messageHandlers?.skydive;
let port=null, session=null, closed=false, authenticated=false, hidden=false, submitted=false;
let pendingLogin=false, handoffTimer=null, locked=null;
let directKeys=false;
let saved=null, automatic=false, offerSaved=false, credentialTimeout;
let unlockKeys=null, expiresAt=0, expiresTimer, selectedUntil=0, selectionTimer, lastLocked=0;
let release=null;
let hostDisplays=null, physicalDisplays=null;
const choice=new DisplayChoice();

const send=s=>{
    if(ios) ios.postMessage(s);
    else if(port) port.postMessage(s);
};

function erase() {
    saved=null;
    clearTimeout(credentialTimeout);
    for (const id of ['account','pass','keys']) el(id).value='';
    if (session) session._rfbCredentials={};
}
function finish(op) {
    if (closed) return;
    closed=true;
    clearTimeout(handoffTimer);
    el('keys').blur();
    el('keybox').hidden=true;
    clearUnlock();
    erase();
    channel.readyState=3;
    try { session?.disconnect(); } catch {}
    session=null;
    el('display').replaceChildren();
    el('login').hidden=el('desktop').hidden=true;
    send(op);
}
function keycode(n) {
    if (authenticated && !hidden && !closed && (!directKeys || locked===true)) session.sendKey(n);
}

// Only the Android direct session opts in, before connecting.
function enableDirectKeys() {
    directKeys=true;
    el('keyboard').hidden=el('resume').hidden=true;
    el('desktop').classList.add('direct');
    el('keys').placeholder=english?'Type on Mac':'在 Mac 上输入';
    el('keys').enterKeyHint='enter';
    el('keys').setAttribute('aria-label',english?'Type in the selected Mac field':'向选中的 Mac 输入框键入');
    for(const id of ['backspace','enter']){
        el(id).onmousedown=e=>e.preventDefault();
    }
}
function updateKeyboard() {
    if(directKeys)el('keybox').hidden=!(authenticated && !hidden && !closed && locked===true);
}

function lockCurrent(){
    return locked===true && !hidden && !closed && !document.hidden && performance.now()-lastLocked<4000;
}
function disarm(){
    clearTimeout(selectionTimer);
    release=null;
    selectedUntil=0;
    el('fillStored').disabled=true;
}
function clearUnlock(){
    disarm();
    clearTimeout(expiresTimer);
    unlockKeys?.fill(0);
    unlockKeys=null;
    el('unlock').hidden=true;
}
function offerUnlock(){
    if(!unlockKeys || !lockCurrent() || performance.now()>=expiresAt)return;
    disarm();
    selectedUntil=performance.now()+10000;
    selectionTimer=setTimeout(disarm,10000);
    el('fillStored').disabled=false;
}
el('fillStored').onclick=e=>{
    if(!e.isTrusted || !unlockKeys || !authenticated || !lockCurrent() ||
            performance.now()>=selectedUntil || performance.now()>=expiresAt)return;
    // Consume before writing. Never retry, including on partial transport failure.
    const symbols=unlockKeys;
    unlockKeys=null;
    clearUnlock();
    try{
        for(const n of symbols)keycode(n);
        keycode(0xff0d);
    }finally{symbols.fill(0);}
};
el('display').addEventListener('pointerdown',disarm,true);
// noVNC's gesturestart is a CustomEvent. Accept a one-finger gesture
// only while its original, trusted touchend is dispatching on the canvas.
el('display').addEventListener('touchend',e=>{
    release=e.isTrusted && unlockKeys ? e : null;
},true);
el('keybox').addEventListener('pointerdown',clearUnlock,true);
el('keys').onfocus=clearUnlock;
window.addEventListener('blur',clearUnlock);
document.addEventListener('visibilitychange',()=>{
    if(directKeys && document.hidden)finish('closed');
});
const channel={
    binaryType:'arraybuffer', protocol:'',readyState:1,
    onopen:null,onmessage:null,onerror:null,onclose:null,
    close(){finish(authenticated?'closed':'failure');},
    send(bytes) {
        if (closed) return;
        const view=new Uint8Array(bytes.buffer,bytes.byteOffset,bytes.byteLength);
        let s='';
        for(let i=0;i<view.length;i+=8192)s+=String.fromCharCode(...view.subarray(i,i+8192));
        send('data:'+btoa(s));
    }
};

// These hooks are deliberately pinned to the reviewed noVNC version. No fallback
// to classic VNC, guest access, or anonymous RFB, even on older protocol versions.
const ARD=30;
class MacSession extends RFB {
    _handleTapEvent(event,button) {
        // Send the tap at its original coordinates before the IME resizes the
        // display. A scroll, drag or multi-finger tap must not open the IME.
        super._handleTapEvent(event,button);
        if(directKeys && authenticated && !closed && !hidden && locked===true &&
                event.detail.type==='onetap' && button===1){
            if(unlockKeys){
                if(release?.eventPhase===Event.AT_TARGET && release.target===this._canvas)offerUnlock();
                return;
            }
            const keys=el('keys');
            keys.focus({preventScroll:true});
            if(document.activeElement===keys)send('keysFocus');
        }
    }
    _handleExtendedDesktopSize() {
        const sock=this._sock;
        if(!sock.rQwait('displays',4)) {
            const count=sock.rQpeek8(), size=4+count*16;
            if(!sock.rQwait('display list',size) && !(this._FBU.x===1 && this._FBU.y!==0)) {
                this.remote=count<=8 ? descriptors(sock.rQpeekBytes(size)) : [];
            }
        }
        // noVNC calls _resize, which fits the selected region before its next request.
        return super._handleExtendedDesktopSize();
    }
    screens() {
        return monitors(hostDisplays,this.remote?.map(s=>s.rect),this._fbWidth,this._fbHeight,physicalDisplays);
    }
    _updateClip() {
        const screens=this.screens();
        const chosen=choice.index(screens,this.remote||[]);
        el('screen').hidden=screens.length<2;
        el('screen').textContent=chosen===screens.length?(english?'All':'全部屏幕'):(english?'Display ':'屏幕 ')+(chosen+1)+'/'+screens.length;
        const display=this._display;
        if(unlockKeys && this.region && !sameRect(this.region,screens[chosen]))clearUnlock();
        this.region=screens[chosen];
        if(!display || !this.region)return super._updateClip();
        const [x,y,w,h]=this.region;
        // noVNC normally disables clipping while scaling. Its autoscale and
        // input mapping both use _viewportLoc, so keep that region in both modes.
        if(!this.boundPan) {
            const move=display.viewportChangePos.bind(display);
            display.viewportChangePos=(dx,dy)=>this.region && !this.scaleViewport
                ? move(...boundedPan(this.region,display._viewportLoc,dx,dy)) : move(dx,dy);
            this.boundPan=true;
        }
        if(!display.clipViewport)display.clipViewport=true;
        const size=this._screenSize();
        const fit=this.scaleViewport || !size.w || !size.h;
        display.viewportChangeSize(fit?w:Math.min(size.w,w),fit?h:Math.min(size.h,h));
        if(fit)display.viewportChangePos(x-display._viewportLoc.x,y-display._viewportLoc.y);
        else display.viewportChangePos(0,0);
        this._setClippingViewport(true);
    }
    fitMonitor() {
        if(!this._display || !this._fbWidth)return;
        this._updateClip();
        this._updateScale();
        if(authenticated && !hidden && !sameRect(this.region||this.full(),this.requested))this.refreshMonitor();
    }
    full() {return [0,0,this._fbWidth,this._fbHeight];}
    refreshMonitor() {RFB.messages.fbUpdateRequest(this._sock,false,...this.full());}

    _isSupportedSecurityType(type) {return type===ARD && super._isSupportedSecurityType(type);}
    _negotiateSecurity() {
        if (this._rfbVersion < 3.7) {finish('unsupported');return false;}
        return super._negotiateSecurity();
    }
    _negotiateAuthentication() {
        if(this._rfbAuthScheme!==ARD){finish('unsupported');return false;}
        return super._negotiateAuthentication();
    }
    _fail(reason) {
        if (!submitted && String(reason).includes("Unsupported security")) {
            finish("unsupported");
            return false;
        }
        return super._fail(reason);
    }
    _handleServerCutText() {
        // Drop server clipboard messages without requesting or exposing contents.
        if(this._sock.rQwait('header',7,1))return false;
        this._sock.rQskipBytes(3);
        const n=Math.abs(this._sock.rQshift32()|0);
        if(n>1024*1024){finish("failure");return false;}
        if(this._sock.rQwait('body',n,8))return false;
        this._sock.rQskipBytes(n);
        return true;
    }
}
const enc=RFB.messages.clientEncodings;
RFB.messages.clientEncodings=(socket,list)=>enc(socket,list.filter(id=>
    // Offscreen pixels are not current when only one monitor is requested.
    id!==encodings.encodingCopyRect &&
    id!==encodings.pseudoEncodingExtendedClipboard &&
    id!==encodings.pseudoEncodingContinuousUpdates &&
    id!==encodings.pseudoEncodingXvp));
const request=RFB.messages.fbUpdateRequest;
RFB.messages.fbUpdateRequest=(socket,incremental,...full)=>{
    if(hidden || closed || !session)return;
    const rect=session.region || full;
    const changed=!sameRect(session.requested,rect);
    session.requested=rect;
    request(socket,incremental && !changed,...rect);
};

function open() {
    if(session || closed || !window.crypto?.subtle) {finish('failure');return;}
    session=new MacSession(el('display'),channel,{shared:true});
    session.resizeSession=false;
    session.scaleViewport=true;
    session.focusOnClick=false;
    session.qualityLevel=5;
    session.addEventListener("credentialsrequired",e=>{
        if(session._rfbAuthScheme!==ARD || !e.detail.types.includes('username') ||
            !e.detail.types.includes('password')) {finish('unsupported');return;}
        if(submitted) {finish("failure");return;}
        if(pendingLogin)return;
        pendingLogin=true;
        if(saved){
            if(!lockCurrent()){finish('failure');return;}
            if(saved.password){
                automatic=true;
                submit(saved.account,saved.password);
                return;
            }
            el('memory').hidden=false;
            el('account').value=saved.account;
            el('rememberAccount').checked=Boolean(saved.account);
            el('login').querySelector('p').textContent=english?'Use the account running MacPilot.':'请使用正在运行 MacPilot 的本地 Mac 账户。';
        }
        el('waiting').hidden=true;
        el('login').hidden=false;
    });
    session.addEventListener("connect",()=>{
        if (!submitted || session._rfbAuthScheme!==ARD){finish('unsupported');return;}
        if(offerSaved && lockCurrent()){
            unlockKeys=Uint32Array.from(session._rfbCredentials.password,keysym);
            expiresAt=performance.now()+90000;
            expiresTimer=setTimeout(clearUnlock,90000);
            el('unlock').hidden=false;
        }
        erase();
        authenticated=true;
        el('waiting').hidden=el('login').hidden=true;
        el('desktop').hidden=false;
        updateKeyboard();
        send("authenticated");
        session.fitMonitor();
        // On older hosts, retain the initial one-shot check. Current hosts
        // notify us when macOS unlocks, even after a second login prompt.
        if(locked===false)checkDesktop();
        else if(locked===null)handoffTimer=setTimeout(checkDesktop,1250);
    });
    session.addEventListener("disconnect",()=>finish(authenticated?'closed':'failure'));
    session.addEventListener("securityfailure",()=>{
        if(!closed && automatic && !authenticated)send('rejectMemory');
        finish("failure");
    });
    send('next');
}
function view(visible) {
    if(!authenticated || !session || closed)return;
    hidden=!visible;
    session.viewOnly=hidden;
    clearUnlock();
    el('keybox').hidden=true;
    el("keys").blur();
    erase();
    updateKeyboard();
    if(visible)session.refreshMonitor();
}
function receive(value) {
    if(closed || typeof value!=='string')return;
    if(value==="language:en" || value==="language:zh")setLanguage(value.slice(9));
    else if(value==="direct-keys" && !ios && !session)enableDirectKeys();
    else if(value.startsWith("memory:") && directKeys && !session && !saved){
        const {account,password}=JSON.parse(value.slice(7));
        if((account!=='' && !valid(account)) || (password!=='' && (!account || !valid(password)))){
            finish('failure');return;
        }
        saved={account,password};
        if(password)credentialTimeout=setTimeout(()=>finish('failure'),30000);
    }
    else if(value==="open")open();
    else if(value==="close")finish("closed");
    else if(value==="check")checkDesktop();
    else if(value.startsWith("status:")) {
        const status=JSON.parse(value.slice(7));
        if(Array.isArray(status.displays)){
            hostDisplays=status.displays;
            physicalDisplays=status.pixelDisplays||null;
            if(authenticated)session.fitMonitor();
        }
        if(typeof status.locked==="boolean"){
            clearTimeout(handoffTimer);
            const unlocked=locked!==false && !status.locked;
            locked=status.locked;
            if(locked)lastLocked=performance.now();
            else clearUnlock();
            updateKeyboard();
            if(unlocked)checkDesktop();
        }
    }
    else if(value==="show" && directKeys){
        // Wake Display requests a repaint only. A delayed repaint must not
        // steal IME focus or reopen input after the Mac has unlocked.
        if(authenticated && !hidden && locked===true)session.refreshMonitor();
    }
    else if(value==="show"||value==="hide"){
        if(value==="show" && locked!==null)locked=true;
        view(value==="show");
    }
    else if(value.startsWith("data:") && session) {
        const data=value.slice(5);
        let b;
        if(Uint8Array.fromBase64)b=Uint8Array.fromBase64(data);
        else {
            const raw=atob(data);
            b=new Uint8Array(raw.length);
            for(let i=0;i<raw.length;i++)b[i]=raw.charCodeAt(i);
        }
        channel.onmessage({data:b.buffer});
        if(!closed)send("next");
    }
}

el('savePassword').onchange=()=>{
    if(el('savePassword').checked)el('rememberAccount').checked=true;
};
el('rememberAccount').onchange=()=>{
    if(!el('rememberAccount').checked)el('savePassword').checked=false;
};
function valid(str){
    return typeof str==='string' && str.length>0 && !/[\x00-\x1f\x7f-\x9f\u2028\u2029]/.test(str) &&
        new TextEncoder().encode(str).length<=63;
}
el('submit').onclick=e=>{
    if(saved && !e.isTrusted)return;
    submit(el('account').value.trim(),el('pass').value);
};
function submit(user,pass){
    if (!pendingLogin || submitted || !session || closed)return;
    if(!valid(user)||!valid(pass)){
        el('hint').textContent=english?'Enter your account and password. Each field supports up to 63 UTF-8 bytes.':'请检查账户和密码。此认证方式每项最多 63 个 UTF-8 字节。';
        return;
    }
    submitted=true;
    pendingLogin=false;
    if(saved){
        if(!lockCurrent()){finish('failure');return;}
        const remember=el('rememberAccount').checked;
        const savePassword=remember && el('savePassword').checked;
        if(!automatic){
            if(remember)send('remember:'+JSON.stringify({account:user,password:savePassword?pass:''}));
            else if(saved.account)send('forgetMemory');
        }
        if(automatic || savePassword){
            offerSaved=true;
            if(!automatic)credentialTimeout=setTimeout(()=>finish('failure'),30000);
        }
        saved=null;
    }
    el('pass').blur();el('account').blur();
    el('account').value=el('pass').value='';
    el('login').hidden=true;
    el('waiting').hidden=false;
    el('waiting').querySelector('h1').textContent=english?"Signing in":"正在验证";
    el('waiting').querySelector('p').textContent=english?"Waiting for the Mac…":"等待 Mac 确认…";
    session.sendCredentials({username:user,password:pass});
}
function checkDesktop() {
    clearTimeout(handoffTimer);
    if(authenticated && !closed && !hidden){view(false);send('resume');}
}
el('desktop').addEventListener('pointerdown',()=>clearTimeout(handoffTimer),true);
el('resume').onclick=checkDesktop;
el('screen').onclick=()=>{
    clearUnlock();
    if(!session || !authenticated || hidden)return;
    const screens=session.screens();
    choice.next(screens,session.remote||[]);
    session.dragViewport=false;
    session.clipViewport=false;
    session.scaleViewport=true;
    el('scale').textContent=english?'1:1':'原尺寸';
    session.fitMonitor();
};
el('scale').onclick=()=>{
    disarm();
    const scale=!session.scaleViewport;
    session.scaleViewport=scale;
    session.clipViewport=!scale;
    session.dragViewport=!scale;
    session.fitMonitor();
    el('scale').textContent=scale?(english?"1:1":"原尺寸"):(english?"Fit":"适应窗口");
};
el('keyboard').onclick=()=>{
    el('keybox').hidden=!el('keybox').hidden;
    if(!el('keybox').hidden) el('keys').focus();
};
el('keys').onbeforeinput=e=>{
    clearUnlock();
    if(e.inputType==="deleteContentBackward") {e.preventDefault();keycode(0xff08);}
    if(directKeys && !e.isComposing && (e.inputType==="insertLineBreak" || e.inputType==="insertParagraph")){
        e.preventDefault();keycode(0xff0d);
    }
};
el('keys').onkeydown=e=>{
    clearUnlock();
    if(e.key==='Enter' && !e.isComposing){
        e.preventDefault();
        if(!directKeys || !e.repeat)keycode(0xff0d);
    }
};
el('keys').onblur=()=>{el('keys').value='';};
el('keys').oninput=e=>{
    clearUnlock();
    if(e.isComposing)return;
    const text=el('keys').value;
    el('keys').value='';
    for(const char of text)if(char.codePointAt(0)>=32)keycode(keysym(char));
};
function keysym(char) {
    const n=char.codePointAt(0);
    return n<=255?n:0x01000000+n;
}
el('backspace').onclick=()=>{clearUnlock();keycode(0xff08);};
el('enter').onclick=()=>{clearUnlock();keycode(0xff0d);};
for(const type of ['copy','cut','paste','drop','contextmenu'])document.addEventListener(type,e=>e.preventDefault());
window.addEventListener('pagehide',()=>finish('closed'));
window.addEventListener('unhandledrejection',event=>{event.preventDefault();finish('failure');});
window.addEventListener('error',event=>{event.preventDefault();finish('failure');});
// iOS calls the page directly. Android accepts commands only from the
// native message port for this single offline document.
if(ios)window.SkyVNC=Object.freeze({receive});
function setupAndroid(e) {
    if (ios || port || !e.ports?.[0] || e.data!=='skydive-port') return;
    port=e.ports[0];
    port.onmessage=({data})=>receive(data);
    send("ready");
}
window.addEventListener("message",setupAndroid);
if(ios)send('ready');
else window.SkyVNCAndroidReady=true;
