const fs=require('fs'),vm=require('vm');
const src=fs.readFileSync('inspect/web_check.js','utf8');
const els={};
function el(id){ if(!els[id]) els[id]={innerHTML:'',textContent:'',style:{},dataset:{},value:'',className:''}; return els[id]; }
const ctx={document:{getElementById:el},window:{},console,setInterval:()=>{},setTimeout:()=>{},clearTimeout:()=>{},
 fetch:()=>Promise.resolve({json:()=>Promise.resolve({})}),prompt:()=>null,confirm:()=>true,alert:()=>{}};
vm.createContext(ctx); vm.runInContext(src,ctx);
const j={rooms:['客厅'],
 gws:[{ip:'192.168.x.x',n:'p8s',on:1,dev:4,i:0,hb:1,cid:'AABBCCDDEEFF0011'},
      {ip:'192.168.x.x',n:'p9s',on:1,dev:1,i:1,hb:0,cid:'1122334455667788'},
      {ip:'192.168.x.x',n:'p8pro',on:0,dev:0,i:2,hb:0,cid:''}],
 gwscan:{found:[]},beacons:[],gw:1,gwall:1,ssid:'x',uid:'x',ip:'192.168.x.x',
 wifi:1,mqtt:1,uptime:60,bindmsg:'',ignored:[],terms:[],binds:[],devs:[]};
j.devs=[
 {t:'light002',n:'客厅灯',rm:'客厅',f:17,ty:'灯控/开关',ct:'switch',r:1,w:1,s:'off',gw:0},
 {t:'light40002',n:'',rm:'',f:18,ty:'调光',ct:'dimmer',r:1,w:1,s:'on#60#4000',gw:0,cc:1},
 {t:'strip008',n:'',rm:'',f:25,ty:'RGBW灯带',ct:'strip',r:1,w:1,s:'on#80#16711680',gw:0},
 {t:'curtain009',n:'',rm:'',f:33,ty:'窗帘',ct:'curtain',r:48,w:1,s:'pause',gw:0},
 {t:'ac005',n:'',rm:'',f:21,ty:'中央空调',ct:'ac',r:1,w:1,s:'on#2#26#3#7',gw:0},
 {t:'thermo010',n:'',rm:'',f:22,ty:'中央地暖',ct:'floor',r:1,w:1,s:'on#23',gw:0},
 {t:'fresh023',n:'',rm:'',f:23,ty:'中央新风',ct:'fresh',r:1,w:1,s:'on#3',gw:0},
 {t:'speaker025',n:'',rm:'',f:24,ty:'背景音乐',ct:'music',r:17,w:1,s:'on#40',gw:0},
 {t:'lock006',n:'',rm:'',f:34,ty:'有线电锁',ct:'lock',r:1,w:1,s:'off',gw:0},
 {t:'panel006',n:'',rm:'',f:97,ty:'总线面板',ct:'panel',r:1,w:0,s:'on#triple',gw:0},
 {t:'sensor004',n:'',rm:'',f:50,ty:'环境传感器',ct:'ro',r:3,w:0,s:'on',gw:0},
 {t:'sensor3004',n:'',rm:'',f:57,ty:'用电量/电表',ct:'meter',r:1,w:0,s:'on#125.678#842.5#221.3#3.81',gw:1,tid:'011BE3011806022F',eb:20.000,sw:'light5002'},
 {t:'light5002',n:'',rm:'',f:17,ty:'灯控/开关',ct:'switch',r:1,w:1,s:'off',gw:2},
 {t:'light41002',n:'',rm:'',f:18,ty:'调光',ct:'dimmer',r:2,w:1,s:'on#30',gw:0}
];
ctx.STATE=j;
ctx.renderDevs(j);
let h=el('rooms').innerHTML;
const cards=h.split('<div class="card').slice(1);
console.log('卡片数:',cards.length,'类型标签数:',(h.match(/class="famtag/g)||[]).length);
console.log('默认平铺无房间块:',!h.includes('<h2>客厅</h2>'),'含全部设备块:',h.includes('<h2>全部设备</h2>'));
const checks=[
 ['调光 亮度+色温', cards[1].includes('亮度')&&cards[1].includes('色温')&&cards[1].includes('60%')],
 ['灯带 亮度+颜色', cards[2].includes('亮度')&&cards[2].includes('type="color"')&&cards[2].includes('value="#ff0000"')&&cards[2].includes('80%')&&cards[2].includes('on#80')],
 ['窗帘 全开/暂停/全关+开度', cards[3].includes('全开')&&cards[3].includes('暂停')&&cards[3].includes('全关')&&cards[3].includes('开度')&&cards[3].includes('class="act"')],
 ['空调 acctl 与选中态', cards[4].includes('acctl')&&cards[4].includes('>2 制冷<')&&cards[4].includes('>26 ℃<')&&cards[4].includes('>3 低<')&&cards[4].includes('>7 摆风<')],
 ['地暖 温度滑块', cards[5].includes('温度')&&cards[5].includes('23℃')],
 ['新风 风速档位', cards[6].includes('风速')&&cards[6].includes('>3 档<')],
 ['背景音乐 音量', cards[7].includes('音量')&&cards[7].includes('40%')],
 ['电锁 开锁按钮', cards[8].includes('点击开锁')],
 ['面板 三击手势', cards[9].includes('三击')&&cards[9].includes('只读')],
 ['环境传感器 类型标签', cards[10].includes('环境传感器')&&cards[10].includes('只读状态')],
 ['卡片显示网关名+IP', cards[0].includes('gwtag')&&cards[0].includes('p8s')&&cards[0].includes('192.168.x.x')],
 ['p9s 卡片网关归属', cards[13].includes('p9s')&&cards[13].includes('192.168.x.x')],
 ['离线网关标记', cards[11].includes('gwtag off')&&cards[11].includes('离线')],
 ['控制项排在电表卡片之前', h.indexOf('light5002')>0&&h.indexOf('light5002')<h.indexOf('sensor3004')],
 ['数量条区分控制与电表', h.includes('共 14 路（控制 13 · 电表 1）')],
 ['非色温调光不显示色温条且不带#cct', cards[12].includes('亮度')&&cards[12].includes('30%')&&!cards[12].includes('色温')&&!cards[12].includes('#4000')],
 ['拖拽/下发期间暂停重渲染', src.includes('Date.now()>=holdUntil')&&typeof ctx.uiHold==='function'],
 ['用电量 清零后净值与原始值', cards[13].includes('105.678')&&cards[13].includes('125.678')&&cards[13].includes('已清零起算')],
 ['电表卡片不再有清零/恢复按钮', !cards[13].includes('energyAct(')&&!cards[13].includes('>清零起算<')&&!cards[13].includes('>恢复累计<')],
 ['操作后单设备刷新', typeof ctx.refreshOne==='function'&&typeof ctx.applyDev==='function'&&typeof ctx.pollDev==='function'&&src.includes('/api/dev?t=')&&src.includes('pollDev(t,seq,targetOf(m),prev,0)')],
 ['指令窗口跳过整包轮询', src.includes('skipFullUntil=Date.now()+')&&src.includes('Date.now()>=skipFullUntil')],
 ['hold 结束立即补渲染', src.includes('holdRenderT')&&src.includes('Date.now()>=holdUntil&&STATE&&STATE.devs')],
 ['过期整包响应丢弃', src.includes('myStamp!==cmdStamp')&&src.includes('var myStamp=cmdStamp')],
 ['整包轮询不被长窗口饿死', src.includes('skipFullUntil=Date.now()+1200')],
 ['空调/窗帘/调光走单设备轮询', src.includes('function acSet')&&src.includes("setc(t,acMsg(d,field,val))")&&src.includes('pollDev')&&src.includes('targetOf(m)')],
 ['用电量 功率/电压/电流', cards[13].includes('842.5 W')&&cards[13].includes('221.3 V')&&cards[13].includes('3.81 A')],
 ['电表卡片含配对开关按钮', cards[13].includes("setc('light5002','on')")&&cards[13].includes('已关 · 点击开启')],
 ['离线设备有删除按钮，在线设备没有', cards[11].includes('delDev(')&&cards[11].includes('>删除<')&&!cards[0].includes('delDev(')],
 ['隐藏离线按钮与离线计数', el('chips').innerHTML.includes('隐藏离线 1')&&el('chips').innerHTML.includes('onclick="toggleHideOff()"')]
];
checks.forEach(c=>console.log((c[1]?'PASS ':'FAIL ')+c[0]));
console.log('acMsg 仅改温度:',ctx.acMsg(j.devs[4],'tmp','28'));
console.log('类型筛选行:',el('fchips').innerHTML.match(/全部类型 \d+|[^>]+? \d+/g).join(' | '));
ctx.curType='50';ctx.renderDevs(j);
h=el('rooms').innerHTML;
console.log('筛选环境传感器: 卡片数',h.split('<div class="card').length-1,'含环境传感器',h.includes('环境传感器'),'不含灯控',!h.includes('灯控/开关'));
ctx.viewMode='gw';ctx.renderDevs(j);
console.log('按网关+类型筛选: 卡片数',el('rooms').innerHTML.split('<div class="card').length-1);
ctx.viewMode='type';ctx.curType='all';ctx.renderDevs(j);
h=el('rooms').innerHTML;
console.log('按类型分类块:',(h.match(/<h2>([^<]+)<\/h2>/g)||[]).join(' '),'卡数',h.split('<div class="card').length-1);
// 隐藏离线设备：过滤掉所属网关离线的 light5002(gw=2,p8pro 离线)，按钮变「显示离线 1」
ctx.viewMode='all';ctx.curType='all';ctx.curGwFilter=-1;ctx.hideOff=true;ctx.renderDevs(j);
var hh=el('rooms').innerHTML;
console.log((hh.split('<div class="card').length-1===13&&!hh.includes('gwtag off')&&el('chips').innerHTML.includes('显示离线 1')&&el('chips').innerHTML.includes('class="chip active" onclick="toggleHideOff()"')?'PASS ':'FAIL ')+'隐藏离线设备过滤');
ctx.hideOff=false;ctx.renderDevs(j);
console.log('分类按钮:',el('chips').innerHTML.includes('按类型'),'版本自愈:',src.includes('location.replace'));
// 模拟精简后的 /api/state（无 ty/ct/w/tid/n/rm/eb）渲染不降级
(function(){
 var slim=JSON.parse(JSON.stringify(j));
 slim.devs.forEach(function(d){delete d.ty;delete d.ct;delete d.w;delete d.tid;if(!d.n)delete d.n;if(!d.rm)delete d.rm;if(d.eb===0)delete d.eb;});
 ctx.viewMode='all';ctx.curType='all';ctx.curGwFilter=-1;ctx.STATE=slim;ctx.renderDevs(slim);
 var sh=el('rooms').innerHTML, sc=sh.split('<div class="card').slice(1);
 var ok=sc.length===j.devs.length&&sc[1].includes('亮度')&&sc[1].includes('色温')&&sc[3].includes('全开')&&sc[4].includes('acctl')
  &&sc[13].includes('电表')&&sc[13].includes("setc('light5002','on')")&&sc[0].includes('灯控/开关');
 console.log((ok?'PASS ':'FAIL ')+'精简包渲染不降级');
})();
ctx.viewMode='all';ctx.curType='all';ctx.curGwFilter=-1;
ctx.gwFilter(1);
h=el('rooms').innerHTML;
console.log('网关筛选 p9s: 卡片数',h.split('<div class="card').length-1,
            '仅 p9s 设备',h.includes('sensor3004')&&!h.includes('light002'),
            '清除筛选按钮',el('chips').innerHTML.includes('清除筛选'));
ctx.gwFilter(1);
const html=fs.readFileSync('web_page.h','utf8');
const otaChecks=[
 ['OTA 上传控件',typeof ctx.otaUpload==='function'&&html.includes('id="otafile"')],
 ['OTA URL 升级',typeof ctx.otaByUrl==='function'&&html.includes('id="otaurl"')],
 ['OTA 接口与重启/电表/清零接口',src.includes("'/api/ota'")&&src.includes("'/api/reboot'")&&src.includes("'/api/meter'")&&src.includes('/api/energy')],
 ['电表全部清零起算按钮',el('fchips').innerHTML.includes('电表全部清零起算')&&el('fchips').innerHTML.includes('恢复原始累计')],
 ['版本号 20261231s',ctx.PAGE_VER==='20261231s'],
 ['2 秒轮询且后台标签页暂停',src.includes('if(!document.hidden&&Date.now()>=skipFullUntil)load();},2000)')&&src.includes("addEventListener('visibilitychange'")],
 ['精简包按f推导品类/控件/可写',ctx.typeName({f:57})==='用电量/电表'&&ctx.ctlOf({f:18})==='dimmer'&&ctx.ctlOf({f:33})==='curtain'&&ctx.ctlOf({f:21})==='ac'&&ctx.ctlOf({f:34})==='lock'&&ctx.ctlOf({f:97})==='panel'&&ctx.ctlOf({f:57})==='meter'&&ctx.isWr({f:17})===true&&ctx.isWr({f:57})===false],
 ['绑定 30 秒倒计时/成功失败通知栏',html.includes('id="lrnbar"')&&html.includes('id="toast"')&&src.includes('学习绑定进行中')&&src.includes("L.res==='ok'")&&src.includes("L.res==='fail'")],
 ['绑定通知函数与系统通知',typeof ctx.toast==='function'&&typeof ctx.beep==='function'&&typeof ctx.unlockNotify==='function'&&src.includes('new Notification')],
 ['场景/房间接口与录制界面',src.includes('/api/scene')&&src.includes('/api/roomop')&&html.includes('id="scnbar"')&&html.includes('id="scnrec"')&&typeof ctx.recScene==='function'&&typeof ctx.runScene==='function'&&typeof ctx.roomOp==='function'],
 ['离线设备删除/恢复界面',html.includes('id="devignbox"')&&html.includes('id="devign"')&&src.includes('/api/devdel?act=del')&&src.includes('/api/devdel?act=restore')&&typeof ctx.delDev==='function'&&typeof ctx.restoreDev==='function'&&src.includes('j.devign')]
];
const ino=fs.readFileSync('thinkhome_esp32_all_devices.ino','utf8');
otaChecks.push(['后端自动扫描/自动添加网关与忽略表',ino.includes('bool autoAddGw(const char* ip)')&&ino.includes('void loadGwIgn()')&&ino.includes('gwIgnAdd(ip);')&&ino.includes('gwScanAuto = true;')&&ino.includes('gwAutoMsg')&&ino.includes('autoAddGw(ip);')&&ino.includes('gwScanAuto ? \"1\" : \"0\"')&&ino.includes('mode == \"allow\"')&&ino.includes('gwign')]);
otaChecks.push(['前端自动扫描提示与已忽略网关展示',html.includes('自动发现并自动加入')&&src.includes("g.auto?'自动扫描 '")&&src.includes('gwign')&&src.includes('不会被自动发现加回')&&typeof ctx.gwAllow==='function']);
otaChecks.push(['后端设备忽略表与devdel接口',ino.includes('web.on("/api/devdel"')&&ino.includes('isDevIgnored(tid, family, route)')&&ino.includes('loadIgnDevs();')&&ino.includes('devign')&&ino.includes('ignDevs')&&ino.includes('void webDevDel()')]);
otaChecks.forEach(c=>console.log((c[1]?'PASS ':'FAIL ')+c[0]));
ctx.toast('绑定成功：客厅灯',true,false);
console.log((el('toast').textContent.includes('绑定成功')&&el('toast').className.includes('ok')?'PASS ':'FAIL ')+'toast 成功样式');
ctx.toast('绑定失败：30 秒内没有检测到按键',false,true);
console.log((el('toast').textContent.includes('绑定失败')&&el('toast').className.includes('bad')?'PASS ':'FAIL ')+'toast 失败样式');
ctx.renderScenes({scenes:[{id:0,n:3,name:'回家'},{id:2,n:5,name:'观影'}]});
console.log((el('scnbar').innerHTML.includes('回家')&&el('scnbar').innerHTML.includes('runScene(0)')&&el('scnbar').innerHTML.includes('recScene()')?'PASS ':'FAIL ')+'场景按钮栏');
ctx.viewMode='room';ctx.curRoom='客厅';ctx.renderDevs(j);
h=el('rooms').innerHTML;
console.log((h.includes('roomOp(')&&h.includes('全开')&&h.includes('全关')?'PASS ':'FAIL ')+'房间全开/全关按钮');
ctx.viewMode='all';ctx.curType='all';ctx.curGwFilter=-1;
