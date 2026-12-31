
function esc(s){return String(s==null?'':s).replace(/[&<>"]/g,function(c){
 return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c];});}
function js(s){return String(s==null?'':s).replace(/\\/g,'\\\\').replace(/'/g,"\\'").replace(/"/g,'&quot;');}
function $(i){return document.getElementById(i);}
function tab(n){
 ['dev','bus','bind','cfg'].forEach(function(x){
  $('p-'+x).style.display=(x===n?'':'none');
  $('tb-'+x).className=(x===n?'tb active':'tb');
 });
}
var PAGE_VER='20261231s';
var viewMode='all';   // 'all'=全部设备平铺(默认，不出现房间)；'room'=单房间；'gw'=按网关分类；'type'=按设备类型分类
var curRoom=null;     // viewMode='room' 时：''=未分组；其它=房间名
var curType='all';    // 设备类型筛选：'all' 或 family 十进制字符串
var curGwFilter=-1;   // 网关筛选：-1=全部；其它=网关索引
var STATE={};
// 隐藏离线设备（所属网关离线）开关：记忆在浏览器本地
var hideOff=false;
try{hideOff=(localStorage.getItem('th_hideoff')==='1');}catch(e){}
function devOff(d,j){
 j=j||STATE||{};
 var g=(j.gws||[]).filter(function(x){return x.i===d.gw;})[0];
 return !g||!g.on;
}
function msg(id,text,bad){
 var e=$(id);e.textContent=text||'';e.className='msg'+(text?(bad?' err':' ok'):'');
}
// ---- 绑定结果通知：顶部横幅 + 提示音 + 系统通知（若已授权） ----
var lrnSeqSeen=-1, lrnDeadline=0, audioCtx=null, lrnFast=null;
var scnSeqSeen=-1, scnDeadline=0, scnFast=null;
function beep(ok){
 try{
  var AC=window.AudioContext||window.webkitAudioContext; if(!AC)return;
  if(!audioCtx)audioCtx=new AC();
  if(audioCtx.state==='suspended')audioCtx.resume();
  var t=audioCtx.currentTime, seq=ok?[880,1320]:[440,300];
  seq.forEach(function(f,i){
   var o=audioCtx.createOscillator(),g=audioCtx.createGain();
   o.type='sine';o.frequency.value=f;
   g.gain.setValueAtTime(0.0001,t+i*0.18);
   g.gain.exponentialRampToValueAtTime(0.25,t+i*0.18+0.02);
   g.gain.exponentialRampToValueAtTime(0.0001,t+i*0.18+0.16);
   o.connect(g);g.connect(audioCtx.destination);
   o.start(t+i*0.18);o.stop(t+i*0.18+0.17);
  });
 }catch(e){}
}
function toast(txt,ok,bad){
 var el=$('toast');el.textContent=txt;
 el.className='toast show '+(bad?'bad':(ok?'ok':''));
 clearTimeout(toast._t);
 toast._t=setTimeout(function(){el.className='toast '+(bad?'bad':(ok?'ok':''));},12000);
}
function unlockNotify(){
 try{ if(window.Notification && Notification.permission==='default') Notification.requestPermission(); }catch(e){}
 try{
  var AC=window.AudioContext||window.webkitAudioContext;
  if(AC){ if(!audioCtx)audioCtx=new AC(); if(audioCtx.state==='suspended')audioCtx.resume(); }
 }catch(e){}
}
setInterval(function(){
 var S=STATE&&STATE.lrn; if(!S||!S.a)return;
 var el=$('lrnbar'); if(!el||el.className.indexOf('run')<0)return;
 var left=Math.max(0,Math.ceil((lrnDeadline-Date.now())/1000));
 el.textContent='学习绑定进行中：'+(S.t||'')+'，请到现场按一下墙开/面板按键… 还剩 '+left+' 秒';
},400);
setInterval(function(){
 var S=STATE&&STATE.scn; if(!S||!S.a)return;
 var el=$('scnrec'); if(!el)return;
 var left=Math.max(0,Math.ceil((scnDeadline-Date.now())/1000));
 el.textContent='正在录制场景「'+(S.name||'')+'」：请在 '+left+' 秒内执行旧系统 App / 面板上的场景…（ESP32 自动记录设备变化）';
},300);
var holdUntil=0;
var holdRenderT=0;
var skipFullUntil=0;   // 刚下发指令后短暂跳过整包 /api/state 轮询
var cmdStamp=0;        // 每下发一次指令 +1，用于丢弃指令前发出的过期整包响应
// 拖动滑块/刚下发指令期间暂停重渲染；hold 结束立即补一次重绘（不必等下一次整包轮询）
function uiHold(ms){
 var d=ms||1200;
 holdUntil=Date.now()+d;
 if(holdRenderT)clearTimeout(holdRenderT);
 holdRenderT=setTimeout(function(){
  if(Date.now()>=holdUntil&&STATE&&STATE.devs)renderDevs(STATE);
 },d+50);
}
function applyDev(d){
 if(!d||!d.t)return false;
 var list=STATE.devs||[],hit=false;
 for(var i=0;i<list.length;i++){if(list[i].t===d.t){list[i]=d;hit=true;break;}}
 if(hit&&Date.now()>=holdUntil)renderDevs(STATE);
 return hit;
}
// 操作后只刷这一路设备状态（/api/dev 单设备），不再整包拉 /api/state
function refreshOne(t){
 fetch('/api/dev?t='+encodeURIComponent(t)).then(function(r){return r.json();})
  .then(function(o){if(o&&o.ok&&o.d)applyDev(o.d);}).catch(function(){});
}
// 指令下发后的"期望状态"：单设备轮询提前结束条件（set# 调参无明确目标返回空）
function targetOf(m){
 m=String(m||'');
 if(m==='on'||m==='off'||m==='pause')return m;
 if(m.indexOf('on#')===0)return m;
 if(m.indexOf('vol#')===0)return 'on#'+m.slice(4);
 return '';
}
var cmdSeq={};
function pollDev(t,seq,tgt,prev,step){
 if(cmdSeq[t]!==seq)return;
 var delays=[250,600,1000,1500,2200,3000];
 if(step>=delays.length)return;
 setTimeout(function(){
  if(cmdSeq[t]!==seq)return;
  fetch('/api/dev?t='+encodeURIComponent(t)).then(function(r){return r.json();}).then(function(o){
   if(cmdSeq[t]!==seq)return;
   var s='';
   if(o&&o.ok&&o.d){applyDev(o.d);s=String(o.d.s||'');}
   if(s&&(tgt?(s===tgt||s.indexOf(tgt+'#')===0):(prev!==null&&s!==prev)))return; // 已生效，停止轮询
   pollDev(t,seq,tgt,prev,step+1);
  }).catch(function(){pollDev(t,seq,tgt,prev,step+1);});
 },delays[step]);
}
// holdMs：滑块拖动后需更久防回弹；按钮/下拉 600ms 即可
function setc(t,m,holdMs){
 uiHold(holdMs||450);
 skipFullUntil=Date.now()+1200;   // 只在指令后 1.2s 内跳过整包，后台 2s 整包节奏不变
 cmdStamp++;
 var seq=cmdSeq[t]=(cmdSeq[t]||0)+1;
 var d0=(STATE.devs||[]).filter(function(x){return x.t===t;})[0];
 var prev=d0?String(d0.s||''):null;
 fetch('/api/set?topic='+encodeURIComponent(t)+'&msg='+encodeURIComponent(m))
  .then(function(){pollDev(t,seq,targetOf(m),prev,0);})
  .catch(function(){msg('dmsg','控制失败：网络异常',true);});
}
function toggleDev(t,s){setc(t,String(s).indexOf('on')===0?'off':'on');}
function rename(t,cur){
 var v=prompt('设备显示名称（留空恢复默认）：',cur||'');
 if(v===null)return;
 fetch('/api/name?topic='+encodeURIComponent(t)+'&name='+encodeURIComponent(v.trim()))
  .then(function(){load();});
}
function moveRoom(t,r){fetch('/api/room?topic='+encodeURIComponent(t)+'&room='+encodeURIComponent(r))
 .then(function(){load();});}
function newRoom(){
 var v=prompt('新房间名称（如 客厅 / 主卧）：','');
 if(v===null)return;
 v=v.trim();if(!v)return;
 fetch('/api/room?add='+encodeURIComponent(v)).then(function(r){return r.json();})
  .then(function(j){if(!j.ok)alert(j.err);viewMode='room';curRoom=v;load();});
}
function delRoom(r){
 if(!confirm('删除房间「'+r+'」？房间内设备会变为未分组。'))return;
 fetch('/api/room?del='+encodeURIComponent(r)).then(function(){if(curRoom===r)viewMode='all';load();});
}
function toggleHideOff(){
 hideOff=!hideOff;
 try{localStorage.setItem('th_hideoff',hideOff?'1':'0');}catch(e){}
 renderDevs(STATE);
}
function delDev(t,name){
 if(!confirm('删除离线设备「'+(name||t)+'」？\n删除后不再显示，也不会被网关重连/上报自动加回；可在页面底部「已删除的离线设备」恢复。'))return;
 fetch('/api/devdel?act=del&topic='+encodeURIComponent(t)).then(function(r){return r.json();}).then(function(j){
  if(j&&j.ok){toast(j.msg||'已删除',true,false);load();}
  else toast('删除失败：'+((j&&j.err)||'未知错误'),false,true);
 }).catch(function(){toast('删除失败：网络错误',false,true);});
}
function restoreDev(i){
 fetch('/api/devdel?act=restore&i='+i).then(function(r){return r.json();}).then(function(j){
  if(j&&j.ok){toast(j.msg||'已恢复',true,false);load();}
  else toast('恢复失败：'+((j&&j.err)||'未知错误'),false,true);
 }).catch(function(){toast('恢复失败：网络错误',false,true);});
}
function opts(items,valOf,txtOf,keep){
 var el=$(items.id),sig=items.list.map(valOf).join('|');
 if(el.dataset.sig===sig)return;
 var old=el.value;el.dataset.sig=sig;
 el.innerHTML=items.list.map(function(x){return '<option value="'+esc(valOf(x))+'">'+esc(txtOf(x))+'</option>';}).join('');
 if(keep&&old)el.value=old;
}
var HW={5:'P8C 8路灯控',8:'8路灯控模块',10:'P9C 断路器',11:'P8C 8路灯控',16:'K8pro 八键面板',
 19:'RGBW 灯带',13:'K8pro 八键面板',24:'P4DC 四路调光',32:'0x0020 模块',59:'0x003B 模块',
 22:'16键总线面板',87:'触摸面板',56:'P9S 主机',132:'P9X-CL 窗帘',128:'P9X-KT 空调',
 129:'P9X-DN 地暖',130:'P9X-XF 新风',131:'P9X-YY 影音'};
// 与固件 CATS 一致；后端已下发 d.ty/d.ct，此处仅作兜底
var FAM={17:'灯控/开关',18:'调光',25:'RGBW灯带',33:'窗帘',21:'中央空调',20:'机械设备风',
 22:'中央地暖',19:'恒温器',23:'中央新风',24:'背景音乐',34:'有线电锁',
 49:'安防',50:'环境传感器',57:'用电量/电表',145:'系统终端',146:'场景编程',
 97:'总线面板',98:'墙开联动',100:'面板绑定',65:'红外遥控',81:'无线遥控',113:'红外转发'};
// 品类→控件类型（与固件 CATS 一致）；后端 /api/state 为精简体积不再下发 ty/ct/w，由 f 推导
var FAM_CT={17:'switch',18:'dimmer',25:'strip',33:'curtain',21:'ac',20:'ro',22:'floor',
 19:'ro',23:'fresh',24:'music',34:'lock',49:'ro',50:'ro',57:'meter',145:'ro',146:'ro',
 97:'panel',98:'panel',100:'panel',65:'panel',81:'panel',113:'panel'};
var FAM_WR={17:1,18:1,25:1,33:1,21:1,22:1,23:1,24:1,34:1};
function isWr(d){return d.w!==undefined?!!Number(d.w):!!FAM_WR[d.f];}
var GEST_CN={single:'单击',double:'双击',triple:'三击',quad:'四击',long:'长按',press:'按下'};
function typeName(d){return d.ty||FAM[d.f]||('0x'+Number(d.f).toString(16).toUpperCase().padStart(2,'0'));}
function devState(d){var p=String(d.s||'').split('#');return {on:p[0]==='on',f:p.slice(1).map(Number)};}
function clamp(v,a,b){return Math.max(a,Math.min(b,v));}
function ctlOf(d){return d.ct||FAM_CT[d.f]||(isWr(d)?'switch':'ro');}
var AC_MODE={1:'制热',2:'制冷',3:'送风',4:'自动',5:'换气',6:'除湿'};
var AC_FAN={0:'自动',1:'高',2:'中',3:'低',4:'很高',5:'很低'};
var AC_SWING={0:'位置0',1:'位置1',2:'位置2',3:'位置3',4:'位置4',5:'位置5',6:'停止',7:'摆风',8:'自动',9:'垂直',10:'水平'};
function gestName(g){return {1:'单击',2:'双击',3:'三击',4:'四击',240:'长按'}[Number(g)]||('0x'+Number(g).toString(16).toUpperCase());}
// 后端固定 5 段：on#模式#温度#风速#摆风（未学到用 0 占位）
function acState(s){var p=String(s||'').split('#');return {on:p[0]==='on',
 mode:parseInt(p[1])||0,tmp:parseInt(p[2])||0,fan:parseInt(p[3])||0,swing:p.length>4?(parseInt(p[4])||0):0};}
function acOpt(map,cur){var h='<option value="">—</option>';
 Object.keys(map).forEach(function(k){h+='<option value="'+k+'"'+(Number(cur)>0&&Number(cur)===Number(k)?' selected':'')+'>'+k+' '+map[k]+'</option>';});
 return h;}
function acMsg(d,field,val){var st=acState(d.s);
 var mode=st.mode||2,tmp=st.tmp||26,fan=st.fan||0,swing=st.swing||0;
 if(field==='mode')mode=Number(val);else if(field==='tmp')tmp=Number(val);
 else if(field==='fan')fan=Number(val);else if(field==='swing')swing=Number(val);
 return (st.on?'on':'set')+'#'+mode+'#'+tmp+'#'+fan+'#'+swing;}
function acSet(t,field,val){var d=(STATE.devs||[]).filter(function(x){return x.t===t;})[0];
 if(!d)return;setc(t,acMsg(d,field,val));}
// 电表清零起算：只保存 ESP32 侧基线，不改动 P9 电表硬件累计寄存器
function energyAct(mode,tid,route){
 fetch('/api/energy?'+new URLSearchParams({mode:mode,tid:tid||'',route:route||''}))
  .then(function(r){return r.json();}).then(function(o){msg('dmsg',o.msg||'操作完成',!o.ok);load();});
}
function energyAll(mode){
 fetch('/api/energy?mode='+mode)
  .then(function(r){return r.json();}).then(function(o){msg('dmsg',o.msg||'操作完成',!o.ok);load();});
}
function renderScenes(j){
 var s=j.scenes||[], h='<span class="chip view" style="cursor:default">场景</span>';
 s.forEach(function(x){
  h+='<span class="chip scn" title="点击执行该场景" onclick="runScene('+x.id+')">▶ '+esc(x.name)+' <em style="font-style:normal;opacity:.65">'+x.n+'</em></span>';
  h+='<span class="chip" title="删除场景" onclick="delScene('+x.id+')">✕</span>';
 });
 h+='<span class="chip add" onclick="recScene()">＋ 录制场景（触发旧系统/面板场景自动抓取）</span>';
 $('scnbar').innerHTML=h;
}
function runScene(id){
 fetch('/api/scene?act=run&id='+id).then(function(r){return r.json();}).then(function(j){
  msg('dmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);
  if(j.ok){uiHold(1500);setTimeout(load,900);setTimeout(load,1800);}
 });
}
function delScene(id){
 if(!confirm('删除该场景？'))return;
 fetch('/api/scene?act=del&id='+id).then(function(r){return r.json();}).then(function(j){
  msg('dmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);load();
 });
}
function recScene(){
 var v=prompt('场景名称（如 回家 / 观影 / 睡眠）：','');
 if(v===null)return; v=v.trim(); if(!v){msg('dmsg','请填写场景名称',true);return;}
 unlockNotify();
 fetch('/api/scene?act=start&name='+encodeURIComponent(v)+'&secs=20').then(function(r){return r.json();})
  .then(function(j){msg('dmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);if(j.ok)load();});
}
function roomOp(r,op){
 fetch('/api/roomop?room='+encodeURIComponent(r)+'&op='+op).then(function(x){return x.json();}).then(function(j){
  msg('dmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);
  if(j.ok){toast(j.msg,true,false);uiHold(1500);setTimeout(load,1200);setTimeout(load,2200);}
 });
}
function hwName(h){return HW[h]||('hw 0x'+Number(h).toString(16).toUpperCase().padStart(4,'0'));}
function ageTxt(s){return s<60?s+' 秒前':(s<3600?Math.floor(s/60)+' 分前':Math.floor(s/3600)+' 小时前');}
var cfgLoaded=false;
function gwName(j,gi){
 var a=(j.gws||[]).filter(function(x){return x.i===gi;});
 return a.length?(a[0].n||a[0].ip):('网关 #'+(Number(gi)+1));
}
function gwFilter(gi){
 curGwFilter=(curGwFilter===gi?-1:gi);
 if(curGwFilter>=0&&viewMode==='gw')viewMode='all';
 renderDevs(STATE);
}
function devCardHtml(d,j){
 var ct=ctlOf(d), st=devState(d), isOn=st.on, F=st.f;
 var ty=typeName(d), T=js(d.t);
 var g=(j.gws||[]).filter(function(x){return x.i===d.gw;})[0];
 var gLabel=gwName(j,d.gw), gIp=g?g.ip:'', gOn=g?g.on:0;
 var gwBadge='<span class="gwtag'+(gOn?'':' off')+'" title="点击只显示 '+esc(gLabel)+' 的设备" onclick="gwFilter('+d.gw+')">⌘ '+esc(gLabel)+
   (gIp?' <em>'+esc(gIp)+'</em>':'')+(gOn?'':' · 离线')+'</span>';
 var h='<div class="card'+(ct==='ac'?' ac':'')+'"><div class="topic">'+esc(d.n||d.t)+
   '<span class="tn">'+esc(d.t)+'</span></div>'+
   '<div class="gwline">'+gwBadge+'<span class="famtag'+(isWr(d)?'':' ro')+'">'+esc(ty)+'</span></div>'+
   '<div class="meta">fam 0x'+Number(d.f).toString(16).toUpperCase().padStart(2,'0')+' · route '+d.r+'</div>'+
   '<div class="state">状态 <b class="'+(isOn?'':'off')+'">'+esc(d.s||'-')+'</b></div>';
 if(ct==='switch'||ct==='lock'){
  var lbl=ct==='lock'?(isOn?'● 已开锁 · 点击关锁':'○ 已关锁 · 点击开锁')
                     :(isOn?'● 已开 · 点击关闭':'○ 已关 · 点击开启');
  h+='<button class="sw '+(isOn?'on':'off')+'" onclick="setc(\''+T+'\',\''+(isOn?'off':'on')+'\')">'+lbl+'</button>';
 }else if(ct==='dimmer'||ct==='strip'){
  var cap=(ct==='dimmer')&&(d.cc===1||d.cc===true);
  var bri=F.length>0?clamp(F[0]||0,0,100):100;
  var cct=cap&&F.length>1&&F[1]>=2000&&F[1]<=7000?F[1]:4000;
  var onCmd='on#'+bri+(cap?'#'+cct:'');
  var cctSuf=cap?('#'+cct):'';
  h+='<button class="sw '+(isOn?'on':'off')+'" onclick="setc(\''+T+'\',\''+(isOn?'off':onCmd)+'\')">'+
     (isOn?'● 已开 · 点击关闭':'○ 已关 · 点击开启')+'</button>';
  h+='<div class="ctlbox"><div class="ctlrow"><label>亮度</label>'+
     '<input type="range" min="0" max="100" value="'+bri+'" oninput="uiHold(1200);this.nextElementSibling.textContent=this.value+\'%\'" onchange="setc(\''+T+'\',\'on#\'+this.value+\''+cctSuf+'\',700)">'+
     '<span class="val">'+bri+'%</span></div>';
  if(ct==='dimmer'){
   if(cap){
    h+='<div class="ctlrow"><label>色温</label>'+
       '<input type="range" min="2000" max="7000" step="100" value="'+cct+'" oninput="uiHold(1200);this.nextElementSibling.textContent=this.value+\'K\'" onchange="setc(\''+T+'\',\'on#'+bri+'#\'+this.value,700)">'+
       '<span class="val">'+cct+'K</span></div>';
   }
  }else{
   var rgb=F.length>1&&F[1]>=0&&F[1]<=0xFFFFFF?F[1]:0xFFFFFF;
   var rh='#'+('000000'+rgb.toString(16)).slice(-6);
   h+='<div class="ctlrow"><label>颜色</label>'+
      '<input type="color" value="'+rh+'" onchange="setc(\''+T+'\',\'on#'+bri+'#\'+parseInt(this.value.slice(1),16),700)">'+
      '<span class="val">RGB</span></div>';
  }
  h+='</div>';
 }else if(ct==='curtain'){
  var pos=isOn?(F.length>0?clamp(F[0]||0,0,100):100):0;
  var pause=String(d.s)==='pause';
  h+='<div class="three">'+
     '<button'+(pos===100?' class="act"':'')+' onclick="setc(\''+T+'\',\'on\')">全开</button>'+
     '<button'+(pause?' class="act"':'')+' onclick="setc(\''+T+'\',\'pause\')">暂停</button>'+
     '<button'+(d.s==='off'?' class="act"':'')+' onclick="setc(\''+T+'\',\'off\')">全关</button></div>';
  h+='<div class="ctlbox"><div class="ctlrow"><label>开度</label>'+
     '<input type="range" min="0" max="100" value="'+pos+'" oninput="this.nextElementSibling.textContent=this.value+\'%\'" onchange="setc(\''+T+'\',\'on#\'+this.value,700)">'+
     '<span class="val">'+pos+'%</span></div></div>';
 }else if(ct==='ac'){
  var stA=acState(d.s);
  h+='<button class="sw '+(isOn?'on':'off')+'" onclick="toggleDev(\''+T+'\',\''+js(d.s)+'\')">'+
     (isOn?'● 已开 · 点击关闭':'○ 已关 · 点击开启')+'</button>';
  var tmpOpt='';for(var t=16;t<=32;t++)tmpOpt+='<option value="'+t+'"'+(stA.tmp===t?' selected':'')+'>'+t+' ℃</option>';
  h+='<div class="acctl">'+
   '<div><label>模式</label><select onchange="acSet(\''+T+'\',\'mode\',this.value)">'+acOpt(AC_MODE,stA.mode)+'</select></div>'+
   '<div><label>温度</label><select onchange="acSet(\''+T+'\',\'tmp\',this.value)">'+tmpOpt+'</select></div>'+
   '<div><label>风速</label><select onchange="acSet(\''+T+'\',\'fan\',this.value)">'+acOpt(AC_FAN,stA.fan)+'</select></div>'+
   '<div><label>摆风</label><select onchange="acSet(\''+T+'\',\'swing\',this.value)">'+acOpt(AC_SWING,stA.swing)+'</select></div>'+
   '</div>';
 }else if(ct==='floor'){
  var ft=F.length>0?clamp(F[0]||22,16,35):22;
  h+='<button class="sw '+(isOn?'on':'off')+'" onclick="setc(\''+T+'\',\''+(isOn?'off':'on#'+ft)+'\')">'+
     (isOn?'● 已开 · 点击关闭':'○ 已关 · 点击开启')+'</button>';
  h+='<div class="ctlbox"><div class="ctlrow"><label>温度</label>'+
     '<input type="range" min="16" max="35" value="'+ft+'" oninput="this.nextElementSibling.textContent=this.value+\'℃\'" onchange="setc(\''+T+'\',\'on#\'+this.value,700)">'+
     '<span class="val">'+ft+'℃</span></div></div>';
 }else if(ct==='fresh'){
  var ff=F.length>0?clamp(F[0]||0,0,5):0;
  h+='<button class="sw '+(isOn?'on':'off')+'" onclick="setc(\''+T+'\',\''+(isOn?'off':'on#'+(ff||2))+'\')">'+
     (isOn?'● 已开 · 点击关闭':'○ 已关 · 点击开启')+'</button>';
  var fo='<option value="0"'+(ff===0?' selected':'')+'>0 自动</option>';
  for(var q=1;q<=5;q++)fo+='<option value="'+q+'"'+(ff===q?' selected':'')+'>'+q+' 档</option>';
  h+='<div class="ctlbox"><div class="ctlrow"><label>风速</label><select onchange="setc(\''+T+'\',\'on#\'+this.value)">'+fo+'</select></div></div>';
 }else if(ct==='music'){
  var mv=F.length>0?clamp(F[0]||0,0,100):30;
  h+='<button class="sw '+(isOn?'on':'off')+'" onclick="setc(\''+T+'\',\''+(isOn?'off':'on#'+(mv||30))+'\')">'+
     (isOn?'● 已开 · 点击关闭':'○ 已关 · 点击开启')+'</button>';
  h+='<div class="ctlbox"><div class="ctlrow"><label>音量</label>'+
     '<input type="range" min="0" max="100" value="'+mv+'" oninput="this.nextElementSibling.textContent=this.value+\'%\'" onchange="setc(\''+T+'\',\''+(isOn?'vol#':'on#')+'\'+this.value,700)">'+
     '<span class="val">'+mv+'%</span></div></div>';
 }else if(ct==='panel'){
  var g=String(d.s||'').split('#')[1]||'';
  h+='<div class="ro">按键事件 · '+esc(GEST_CN[g]||g)+'（只读）</div>';
 }else if(ct==='meter'){
  function mv(i,dec){return (F.length>i&&Number(F[i])>0)?Number(F[i]).toFixed(dec):'—';}
  var base=Number(d.eb)||0, raw=F.length>0?F[0]:0;
  var kwh=F.length>0?Math.max(0,raw-base).toFixed(3):'—';
  h+='<div class="meterbox"><div class="kwh">'+kwh+'<small>kWh（度）'+(base>0?' · 清零后':'')+'</small></div>'+
     '<div class="mrows"><span>实时功率 <b>'+mv(1,1)+' W</b></span><span>电压 <b>'+mv(2,1)+' V</b></span><span>电流 <b>'+mv(3,2)+' A</b></span></div>'+
     (base>0?'<div class="mbase">已清零起算 · 电表原始累计 '+raw.toFixed(3)+' kWh</div>':'')+'</div>';
  // P9C 断路器：电表与开关同一终端同一通道，卡片上直接给开关按钮
  if(d.sw){
   var swd=(j.devs||[]).filter(function(x){return x.t===d.sw;})[0];
   if(swd){
    var won=String(swd.s||'')==='on';
    h+='<button class="sw '+(won?'on':'off')+'" onclick="setc(\''+js(swd.t)+'\',\''+(won?'off':'on')+'\')">'+
       (won?'● 已开 · 点击关闭':'○ 已关 · 点击开启')+'</button>';
   }
  }
 }else{
  h+='<div class="ro" style="margin-bottom:8px">只读状态</div>';
 }
 h+='<div class="mini"><select onchange="moveRoom(\''+T+'\',this.value)"><option value="">未分组</option>';
 j.rooms.forEach(function(r){h+='<option value="'+esc(r)+'"'+(d.rm===r?' selected':'')+'>'+esc(r)+'</option>';});
 h+='</select><a href="javascript:rename(\''+T+'\',\''+js(d.n)+'\')">改名</a>';
 if(devOff(d,j))h+='<a class="del" href="javascript:delDev(\''+T+'\',\''+js(d.n||'')+'\')" title="删除该离线设备（可在页面底部恢复）">删除</a>';
 h+='</div></div>';
 return h;
}
function cntHtml(list){
 var m=list.filter(function(d){return ctlOf(d)==='meter';}).length;
 return m?('共 '+list.length+' 路（控制 '+(list.length-m)+' · 电表 '+m+'）'):(list.length+' 路');
}
function roomBlockHtml(name,list,j,delBtn){
 var h='<div class="room"><div class="roomhd"><h2>'+esc(name)+'</h2><span class="cnt">'+cntHtml(list)+'</span>';
 if(delBtn&&name!=='未分组'&&name!=='全部设备'&&name!=='未归属网关'){
  h+='<span class="grow"></span>'+
     '<button class="btn" title="自动拉取本房间所有灯光设备（含电表配对的 P9C 开关）" style="margin:0;padding:4px 10px;font-size:11px" onclick="roomOp(\''+js(name)+'\',\'on\')">全开</button>'+
     '<button class="btn" title="自动拉取本房间所有灯光设备（含电表配对的 P9C 开关）" style="margin:0;padding:4px 10px;font-size:11px" onclick="roomOp(\''+js(name)+'\',\'off\')">全关</button>'+
     '<button class="btn danger" style="margin:0;padding:4px 10px;font-size:11px" onclick="delRoom(\''+js(name)+'\')">删除房间</button>';
 }
 h+='</div>';
 if(!list.length){h+='<div class="hint">'+(hideOff?'该房间的设备均已离线并被隐藏，点上方「显示离线」查看':'暂无设备，可从其它设备的「房间」下拉移入')+'</div></div>';return h;}
 h+='<div class="grid">';
 list.forEach(function(d){h+=devCardHtml(d,j);});
 h+='</div></div>';
 return h;
}
function gwBlockHtml(g,list,j){
 var h='<div class="room"><div class="roomhd"><h2>'+esc(g.n||g.ip)+'</h2>'+
   '<span class="badge '+(g.on?'on':'off')+'">'+(g.on?'在线':'离线')+'</span>'+
   '<span class="cnt">'+cntHtml(list)+' · '+esc(g.ip)+(g.hb===1?' · 心跳06自适应':'')+'</span>'+
   (g.on?'':'<span class="cnt">离线时请检查该网关供电/网线或断电重启</span>')+
   '<span class="grow"></span><button style="padding:4px 10px;font-size:11px" onclick="gwRename(\''+js(g.ip)+'\',\''+js(g.n||'')+'\')">改名</button></div>';
 if(!list.length){h+='<div class="hint">该网关暂无设备，等待扫线发现</div></div>';return h;}
 h+='<div class="grid">';
 list.forEach(function(d){h+=devCardHtml(d,j);});
 h+='</div></div>';
 return h;
}
function byType(list){
 return curType==='all'?list:list.filter(function(d){return String(d.f)===String(curType);});
}
function renderDevs(j){
 var offN=(j.devs||[]).filter(function(d){return devOff(d,j);}).length;
 var src=hideOff?j.devs.filter(function(d){return !devOff(d,j);}):j.devs;
 var base=curGwFilter>=0?src.filter(function(d){return d.gw===curGwFilter;}):src;
 var byT=byType(base), scope;
 if(viewMode==='gw'||viewMode==='type') scope=base;
 else if(viewMode==='room')scope=curRoom===''?base.filter(function(d){return !d.rm;})
                                             :base.filter(function(d){return d.rm===curRoom;});
 else                     scope=base;
 var kinds={};base.forEach(function(d){kinds[d.f]=1;});
 var kindN=Object.keys(kinds).length;
 var ch='<span class="chip view'+(viewMode==='all'?' active':'')+'" onclick="viewMode=\'all\';renderDevs(STATE)">全部 '+byT.length+'</span>'+
        '<span class="sep"></span>';
 if(curGwFilter>=0) ch+='<span class="chip active" onclick="gwFilter('+curGwFilter+')">✕ '+esc(gwName(j,curGwFilter))+' · 清除筛选</span>';
 j.rooms.forEach(function(r){
  var n=byT.filter(function(d){return d.rm===r;}).length;
  ch+='<span class="chip'+(viewMode==='room'&&curRoom===r?' active':'')+'" onclick="viewMode=\'room\';curRoom=\''+js(r)+'\';renderDevs(STATE)">'+esc(r)+' '+n+'</span>';
 });
 var un=byT.filter(function(d){return !d.rm;}).length;
 ch+='<span class="chip'+(viewMode==='room'&&curRoom===''?' active':'')+'" onclick="viewMode=\'room\';curRoom=\'\';renderDevs(STATE)">未分组 '+un+'</span>';
 ch+='<span class="chip view'+(viewMode==='gw'?' active':'')+'" onclick="viewMode=\'gw\';renderDevs(STATE)">⌘ 按网关 '+(j.gws||[]).length+'</span>';
 ch+='<span class="chip view'+(viewMode==='type'?' active':'')+'" onclick="viewMode=\'type\';renderDevs(STATE)">▦ 按类型 '+kindN+'</span>';
 ch+='<span class="chip add" onclick="newRoom()">＋ 新建房间</span>';
 ch+='<span class="chip'+(hideOff?' active':'')+'" onclick="toggleHideOff()" title="隐藏/显示所属网关离线的设备（拆掉网关后用）">'+(hideOff?'显示':'隐藏')+'离线 '+offN+'</span>';
 $('chips').innerHTML=ch;
 // 第二行：设备类型筛选（数量随房间/网关视图联动）
 var seen={},types=[];
 scope.forEach(function(d){if(!seen[d.f]){seen[d.f]=1;types.push(Number(d.f));}});
 types.sort(function(a,b){return a-b;});
 var fc='<span class="chip view'+(curType==='all'?' active':'')+'" onclick="curType=\'all\';renderDevs(STATE)">全部类型 '+scope.length+'</span><span class="sep"></span>';
 types.forEach(function(f){
  var same=scope.filter(function(d){return Number(d.f)===f;});
  fc+='<span class="chip'+(String(curType)===String(f)?' active':'')+'" onclick="curType=\''+f+'\';renderDevs(STATE)">'+esc(typeName(same[0]))+' '+same.length+'</span>';
 });
 if(scope.some(function(d){return ctlOf(d)==='meter';}))
  fc+='<span class="sep"></span><span class="chip add" onclick="energyAll(\'clearall\')">⟲ 电表全部清零起算</span>'+
     '<span class="chip add" onclick="energyAll(\'restoreall\')">↺ 恢复原始累计</span>';
 $('fchips').innerHTML=fc;
 var shown=byType(scope), h='';
 // 控制项排前、电表卡片排后（同块内保持原顺序）：避免开机后电表帧先到把 P9 控制项顶到很下面
 var mtrShown=shown.filter(function(d){return ctlOf(d)==='meter';});
 if(mtrShown.length)shown=shown.filter(function(d){return ctlOf(d)!=='meter';}).concat(mtrShown);
 if(viewMode==='all'){
  h=roomBlockHtml('全部设备',shown,j,false);   // 纯平铺，不出现客厅/主卧等房间块
 }else if(viewMode==='gw'){
  (j.gws||[]).forEach(function(g){
   var list=shown.filter(function(d){return d.gw===g.i;});
   if(list.length)h+=gwBlockHtml(g,list,j);
  });
  var orphan=shown.filter(function(d){
   return !(j.gws||[]).some(function(g){return g.i===d.gw;});
  });
  if(orphan.length)h+=roomBlockHtml('未归属网关',orphan,j,false);
 }else if(viewMode==='type'){
  var grp={},order=[];
  shown.forEach(function(d){
   if(!grp[d.f]){grp[d.f]=[];order.push(Number(d.f));}
   grp[d.f].push(d);
  });
  order.sort(function(a,b){return a-b;});
  order.forEach(function(f){
   h+=roomBlockHtml(typeName(grp[f][0]),grp[f],j,false);
  });
 }else{
  h=roomBlockHtml(curRoom===''?'未分组':curRoom,shown,j,true);
 }
 if(!shown.length)h='<div class="hint" style="padding:14px 0">'+(hideOff&&offN?'已隐藏 '+offN+' 台离线设备，点上方「显示离线」查看':'当前筛选条件下没有设备，可切换「全部类型」。')+'</div>';
 $('rooms').innerHTML=h;
}
function load(){
 var myStamp=cmdStamp;
 fetch('/api/state').then(function(r){return r.json();}).then(function(j){
  if(myStamp!==cmdStamp)return;   // 指令前发出的整包响应已过期，丢弃，避免把刚操作的状态盖回旧值
  if(j.ver&&j.ver!==PAGE_VER){
   location.replace('/?v='+encodeURIComponent(j.ver)+'&_='+Date.now());
   return;
  }
  STATE=j;
  $('bar').innerHTML=
   '<span class="pill '+(j.wifi?'ok':'bad')+'">WiFi '+(j.wifi?'已连接':'断开')+' · '+esc(j.ssid)+' · '+esc(j.ip)+'</span>'+
   '<span class="pill '+(j.gw?'ok':'bad')+'">网关 '+j.gw+'/'+(j.gwall||0)+' 在线</span>'+
   '<span class="pill '+(j.mqtt?'ok':'bad')+'">巴法云 '+(j.mqtt?'在线':'离线')+'</span>'+
   (j.ap?'<span class="pill warn">配网热点模式 · 192.168.4.1</span>':'')+
   '<span class="grow"></span><span class="pill">'+j.devs.length+' 路 · '+j.terms.length+' 模块 · 运行 '+Math.floor(j.uptime/60)+' 分</span>';
  $('diag').textContent=(j.sweep?' · 总线扫线中':'')+(j.cmdq?' · '+j.cmdq+' 条指令待补发':'');
  if(Date.now()>=holdUntil)renderDevs(j);   // 拖动滑块/刚下发指令期间暂停重渲染，避免滑块被旧状态弹回
  renderScenes(j);
  var o=j.ota||{};
  $('otainfo').textContent='当前固件 '+o.ver+' · 编译 '+o.build+' · 运行分区 '+o.sketch+' B · OTA 可用 '+o.free+' B';
  if(o.busy){$('otaprog').style.width=(o.pct||0)+'%';msg('otamsg',o.msg||'升级中…');}
  else if(o.err){msg('otamsg',o.msg||'上次升级失败',true);}
  $('terms').innerHTML=j.terms.length?j.terms.map(function(t){
   return '<tr><td>'+esc(t.t)+(t.n?'<br><b>'+esc(t.n)+'</b>':'')+'</td>'+
    '<td>'+esc(hwName(t.hw))+'<br><span class="hint">'+esc(gwName(j,t.gw))+'</span></td>'+
    '<td>'+esc(t.v)+'</td><td>'+t.phy+'</td><td>0x'+Number(t.f).toString(16).toUpperCase()+'</td><td>'+(t.g||'—')+'</td>'+
    '<td><span class="badge '+(t.on?'on':'off')+'">'+(t.on?'在线':'离线')+'</span><br><span class="hint">'+ageTxt(t.age)+'</span></td>'+
    '<td><button style="margin:0 4px 4px 0;padding:4px 9px;font-size:11px" onclick="renameTerm(\''+js(t.t)+'\',\''+js(t.n||'')+'\')">改名</button>'+
    '<button class="btn danger" style="margin:0;padding:4px 9px;font-size:11px" onclick="delTerm(\''+js(t.t)+'\')">删除</button></td></tr>';}).join('')
   :'<tr><td colspan="8">暂无终端，点「立即扫描总线」</td></tr>';
  $('ignored').innerHTML=j.ignored.length?j.ignored.map(function(t){
   return '<button onclick="restoreTerm(\''+js(t)+'\')">'+esc(t)+' · 恢复</button>';}).join('')
   :'<span class="hint">无</span>';
  var DG=j.devign||[],dgb=$('devignbox');
  if(dgb){
   dgb.style.display=DG.length?'':'none';
   $('devign').innerHTML=DG.map(function(t){
    return '<button onclick="restoreDev('+t.i+')">'+esc(t.n||t.t)+' · '+esc(t.t)+' · 恢复</button>';}).join('');
  }
  $('binds').innerHTML=j.binds.length?j.binds.map(function(b){
   return '<tr><td>'+esc(b.t)+'</td><td>'+b.k+'</td><td>'+gestName(b.g)+
    '</td><td>0x'+Number(b.ty).toString(16).toUpperCase()+'</td><td>'+b.a1+'</td></tr>';}).join('')
   :'<tr><td colspan="5">暂无绑定回执（网关会主动上报，或绑定后显示）</td></tr>';
  msg('bmsg',j.bindmsg);msg('bmsg2',j.bindmsg);
  // 学习绑定状态条 + 成功/失败通知
  var L=j.lrn||{};
  lrnDeadline=L.a?(Date.now()+(L.left||0)*1000):0;
  var lb=$('lrnbar');
  if(lb){
   if(L.a){lb.className='lrnbar run';lb.textContent='学习绑定进行中：'+(L.t||'')+'，请到现场按一下墙开/面板按键… 还剩 '+(L.left||0)+' 秒';}
   else if(L.res==='ok'){lb.className='lrnbar ok';lb.textContent=L.m||'绑定成功';}
   else if(L.res==='fail'){lb.className='lrnbar bad';lb.textContent=L.m||'绑定失败';}
   else {lb.className='lrnbar';lb.textContent='';}
  }
  if(L.seq&&L.seq!==lrnSeqSeen){
   if(lrnSeqSeen>=0&&!L.a&&(L.res==='ok'||L.res==='fail')){
    var good=(L.res==='ok'), txt=L.m||(good?'绑定成功':'绑定失败');
    toast(txt,good,!good);beep(good);
    try{ if(window.Notification&&Notification.permission==='granted')
     new Notification(good?'开关绑定成功':'开关绑定失败',{body:txt,tag:'th-bind'}); }catch(e){}
   }
   lrnSeqSeen=L.seq;
  }
  if(L.a&&!lrnFast){ lrnFast=setInterval(function(){
   if(document.hidden)return;
   if(STATE.lrn&&STATE.lrn.a)load();
   else {clearInterval(lrnFast);lrnFast=null;}
  },1200); }
  // 场景录制：状态条（倒计时/成功/失败）+ 完成通知
  var S=j.scn||{}, sr=$('scnrec');
  scnDeadline=S.a?(Date.now()+(S.left||0)*1000):0;
  if(sr){
   if(S.a){sr.className='lrnbar run';}
   else if(S.res==='ok'){sr.className='lrnbar ok';sr.textContent=S.m||'场景已添加';}
   else if(S.res==='fail'){sr.className='lrnbar bad';sr.textContent=S.m||'场景录制失败';}
   else {sr.className='lrnbar';sr.textContent='';}
  }
  if(S.a)scnSeqSeen=S.seq||scnSeqSeen;
  if(S.seq&&S.seq!==scnSeqSeen){
   if(!S.a&&(S.res==='ok'||S.res==='fail')&&scnSeqSeen>=0){
    var sogood=(S.res==='ok'), stxt=S.m||(sogood?'场景已添加':'场景录制失败');
    toast(stxt,sogood,!sogood);beep(sogood);
    try{ if(window.Notification&&Notification.permission==='granted')
     new Notification(sogood?'场景录制完成':'场景录制失败',{body:stxt,tag:'th-scene'}); }catch(e){}
   }
   scnSeqSeen=S.seq;
  }
  if(S.a&&!scnFast){ scnFast=setInterval(function(){
    if(document.hidden)return;
    if(STATE.scn&&STATE.scn.a)load(); else {clearInterval(scnFast);scnFast=null;}
  },1000); }
  var wd=j.devs.filter(isWr).length;
  var pd=j.devs.filter(function(d){return ctlOf(d)==='panel';}).length;
  var pt=j.terms.filter(function(t){return t.hw===0x13||t.hw===0x16||t.hw===0x57;}).length;
  if($('bkinfo'))$('bkinfo').innerHTML='当前可绑定目标 <b>'+wd+'</b> 路；现场已识别面板/墙开终端 <b>'+Math.max(pd,pt)+'</b> 个'+
   (Math.max(pd,pt)===0?'（绑定学习时只要在 30 秒内按一下要用的墙开/面板键即可，网关会直接学习并回执）':'');
  opts({id:'btgt',list:j.terms},function(t){return t.t;},
       function(t){return hwName(t.hw)+' · '+t.t.slice(-4)+' (phy '+t.phy+')';},true);
  opts({id:'bpanel',list:j.terms},function(t){return t.t;},
       function(t){return hwName(t.hw)+' · '+t.t.slice(-4);},true);
  opts({id:'elight',list:j.devs.filter(isWr)},function(d){return d.t;},
       function(d){return (d.n||d.t)+' · '+d.t+' · '+gwName(j,d.gw);},true);
  renderGw(j.gwscan);
  renderGwList(j.gws);
  if(!cfgLoaded){$('cssid').value=j.ssid;$('cuid').value=j.uid;cfgLoaded=true;}
 }).catch(function(){$('bar').innerHTML='<span class="pill bad">无法读取状态</span>';});
}
(function(){
 var s='';for(var i=1;i<=64;i++)s+='<option value="'+i+'">CH'+i+'</option>';$('bch').innerHTML=s;
 var k='';for(i=1;i<=10;i++)k+='<option value="'+i+'">键 '+i+'</option>';$('bkey').innerHTML=k;
})();
function renameTerm(t,cur){
 var v=prompt('模块名称（留空恢复型号名）：',cur||'');
 if(v===null)return;
 fetch('/api/term?mode=name&tid='+encodeURIComponent(t)+'&name='+encodeURIComponent(v.trim()))
  .then(function(r){return r.json();}).then(function(j){msg('bmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);load();});
}
function gwRename(ip,cur){
 var v=prompt('网关名称（留空恢复用 IP 显示）：',cur||'');
 if(v===null)return;
 fetch('/api/gateway?mode=name&ip='+encodeURIComponent(ip)+'&name='+encodeURIComponent(v.trim()))
  .then(function(r){return r.json();}).then(function(j){msg('gwmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);load();});
}
function scan(){fetch('/api/scan').then(function(r){return r.json();}).then(function(j){
 msg('bmsg',j.ok?'已触发扫线，约 30 秒后新模块上线':('失败：'+j.err),!j.ok);load();});}
function delTerm(t){
 if(!confirm('删除终端 '+t+' 及其全部设备通道？删除后不会再自动上线，可在下方「已删除的终端」恢复。'))return;
 fetch('/api/term?mode=del&tid='+encodeURIComponent(t)).then(function(r){return r.json();})
  .then(function(j){msg('bmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);load();});
}
function restoreTerm(t){
 fetch('/api/term?mode=restore&tid='+encodeURIComponent(t)).then(function(r){return r.json();})
  .then(function(j){msg('bmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);load();});
}
function easyBind(){
 var t=$('elight').value;if(!t){msg('bmsg2','请先选择一盏灯/开关',true);return;}
 unlockNotify();
 fetch('/api/bind?mode=easy&topic='+encodeURIComponent(t)).then(function(r){return r.json();})
  .then(function(j){
   msg('bmsg2',j.ok?j.msg:('失败：'+j.err),!j.ok);
   if(j.ok){toast('学习绑定已开始，请在 30 秒内按墙开/面板按键',false,false);load();}
  });
}
function doBind(m){
 var q='mode='+m+'&target='+encodeURIComponent($('btgt').value)+
   '&ch='+$('bch').value+'&panel='+encodeURIComponent($('btid').value.trim()||$('bpanel').value)+
   '&key='+$('bkey').value+'&g='+$('bg').value+'&gch='+$('bgch').value.trim();
 fetch('/api/bind?'+q).then(function(r){return r.json();}).then(function(j){
  msg('bmsg2',j.ok?('成功：'+j.msg+(j.gch?'（全局通道 '+j.gch+'）':'')):('失败：'+j.err),!j.ok);load();});
}
function saveCfg(){
 var body='ssid='+encodeURIComponent($('cssid').value.trim())+
   '&pass='+encodeURIComponent($('cpass').value)+
   '&uid='+encodeURIComponent($('cuid').value.trim());
 fetch('/api/config',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body})
  .then(function(r){return r.json();}).then(function(j){
   msg('cmsg',j.ok?(j.msg+'；若换了 WiFi，请用新 IP 重新打开本页'):('失败：'+j.err),!j.ok);
  });
}
function wifiScan(){
 $('wifis').innerHTML='<span class="hint">扫描中…</span>';
 fetch('/api/wifiscan').then(function(r){return r.json();}).then(function(j){
  $('wifis').innerHTML=j.nets.length?j.nets.map(function(n){
   return '<button onclick="$(\'cssid\').value=\''+js(n.s)+'\'">'+esc(n.s)+' ('+n.r+'dBm)</button>';}).join('')
   :'<span class="hint">未扫描到网络</span>';
 });
}
function renderGwFound(f){
 var added=(STATE.gws||[]).map(function(x){return x.ip;});
 $('gws').innerHTML=f.length?f.map(function(o){
  var ip=o.ip||o,k=o.k||1;
  var got=added.indexOf(ip)>=0;
  var label=ip+(k===3?' · UDP 1011 广播'+(o.cid?' · coord '+o.cid.slice(0,8):''):(k===2?' · 网页设备(可能 P9S)':' · 3030 网关'));
  return '<button '+(got?'disabled':'')+' onclick="gwAdd(\''+js(ip)+'\')">'+
         (got?'✓ 已添加 ':'＋ 添加 ')+esc(label)+'</button>';
 }).join(''):'<span class="hint">暂无结果，点「开始扫描网关」</span>';
}
function renderGw(g){
 if(!g)return;
 $('gwprog').style.width=(g.active?g.pct:(g.done?100:0))+'%';
 $('gwtxt').textContent=g.active?((g.auto?'自动扫描 ':'扫描中 ')+g.pct+'%…'):(g.done?'扫描完成，发现 '+g.found.length+' 台':(STATE.beacons&&STATE.beacons.length?('已收到 '+STATE.beacons.length+' 台 1011 广播'):''));
 renderGwFound(g.found||[]);
}
function gwScan(mode){
 var u='/api/gwscan'+(mode==='start'?'?mode=start':'');
 fetch(u).then(function(r){return r.json();}).then(function(j){
  renderGwFound(j.found||[]);
  $('gwprog').style.width=(j.active?j.pct:(j.done?100:0))+'%';
  $('gwtxt').textContent=j.active?('扫描中 '+j.pct+'%…'):(j.done?'扫描完成，发现 '+j.found.length+' 台':'');
  if(j.active)setTimeout(function(){gwScan('poll');},1500);
 });
}
function renderGwList(list){
 var a=list||[];
 var h=a.length?a.map(function(g){
  return '<div class="gwrow"><span class="gip">'+esc(g.n||g.ip)+'</span>'+
   (g.n?'<span class="hint">'+esc(g.ip)+'</span>':'')+
   '<span class="badge '+(g.on?'on':'off')+'">'+(g.on?'在线':'离线')+'</span>'+
   '<span class="hint">'+(g.dev||0)+' 路设备 · 网关 #'+(g.i+1)+
    (g.hb===1?' · 心跳06自适应':(g.hb===2?' · 心跳短16':''))+
    (g.cid?' · coord '+esc(g.cid.slice(0,8)):'')+'</span>'+
   (g.on?'':'<span class="hint">离线：确认供电/网线；3030 可能被占，断电重启该网关可恢复</span>')+
   '<span class="grow"></span><button onclick="gwRename(\''+js(g.ip)+'\',\''+js(g.n||'')+'\')">改名</button>'+
   '<button class="btn danger" style="margin:0" onclick="gwDel(\''+js(g.ip)+'\')">移除</button></div>';
 }).join(''):'<span class="hint">还没有网关，点下方「开始扫描网关」或手填 IP 添加</span>';
 var ig=(STATE&&STATE.gwign)||[];
 if(ig.length)h+='<div class="hint" style="margin-top:6px">已手动移除、不会被自动发现加回：'+ig.map(function(x){return '<button style="margin:2px 4px 0 0;padding:3px 8px;font-size:11px" onclick="gwAllow(\''+js(x)+'\')">'+esc(x)+' · 恢复自动发现</button>';}).join('')+'</div>';
 $('gwlist').innerHTML=h;
}
function gwAdd(ip){
 var v=(ip||$('cgwadd').value||'').trim();
 if(!v){msg('gwmsg','请填写网关 IP',true);return;}
 fetch('/api/gateway?mode=add&ip='+encodeURIComponent(v)).then(function(r){return r.json();})
  .then(function(j){msg('gwmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);if(j.ok){$('cgwadd').value='';load();}});
}
function gwAllow(ip){
 fetch('/api/gateway?mode=allow&ip='+encodeURIComponent(ip)).then(function(r){return r.json();})
  .then(function(j){msg('gwmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);load();});
}
function gwDel(ip){
 if(!confirm('移除网关 '+ip+'？该网关下的设备通道会一并移除。'))return;
 fetch('/api/gateway?mode=del&ip='+encodeURIComponent(ip)).then(function(r){return r.json();})
  .then(function(j){msg('gwmsg',j.ok?j.msg:('失败：'+j.err),!j.ok);load();});
}
function apOn(mode){
 var u='/api/apmode'+(mode==='off'?'?mode=off':'');
 fetch(u).then(function(r){return r.json();}).then(function(j){
  msg('amsg',j.ok?(mode==='off'?j.msg:('已开启热点 ThinkHome-Setup，手机连上后打开 http://'+j.ap+'/')):('失败：'+j.err),!j.ok);
 });
}
function otaUpload(){
 var f=$('otafile').files[0];
 if(!f){msg('otamsg','请先选择 .bin 固件文件',true);return;}
 if(!confirm('确认升级固件「'+f.name+'」？升级期间请勿断电，完成后设备自动重启（约 20 秒）。'))return;
 var x=new XMLHttpRequest();
 x.open('POST','/api/ota');
 x.upload.onprogress=function(e){
  if(e.lengthComputable)$('otaprog').style.width=Math.round(e.loaded*100/e.total)+'%';
 };
 x.onload=function(){
  try{var j=JSON.parse(x.responseText);msg('otamsg',j.ok?j.msg:('升级失败：'+j.err),!j.ok);}
  catch(e){msg('otamsg','升级响应异常：HTTP '+x.status,true);}
 };
 x.onerror=function(){msg('otamsg','上传失败：连接中断',true);};
 var fd=new FormData();fd.append('file',f,f.name);
 msg('otamsg','上传中 '+Math.round(f.size/1024)+' KB…');
 x.send(fd);
}
function otaByUrl(){
 var u=$('otaurl').value.trim();
 if(!u){msg('otamsg','请填写固件 http(s) 下载地址',true);return;}
 if(!confirm('确认从 URL 下载并升级固件？升级期间请勿断电，完成后设备自动重启。'))return;
 fetch('/api/ota?url='+encodeURIComponent(u)).then(function(r){return r.json();})
  .then(function(j){msg('otamsg',j.ok?j.msg:('失败：'+j.err),!j.ok);});
}
function rebootDev(){
 if(!confirm('重启 ESP32？约 20 秒后恢复。'))return;
 fetch('/api/reboot').then(function(r){return r.json();})
  .then(function(j){msg('otamsg',j.msg||'正在重启…');});
}
function refreshMeter(){
 fetch('/api/meter').then(function(r){return r.json();})
  .then(function(j){msg('otamsg',j.ok?j.msg:('失败：'+j.err),!j.ok);setTimeout(load,2500);});
}
load();setInterval(function(){if(!document.hidden&&Date.now()>=skipFullUntil)load();},2000);
if(document.addEventListener)document.addEventListener('visibilitychange',function(){if(!document.hidden)load();});
