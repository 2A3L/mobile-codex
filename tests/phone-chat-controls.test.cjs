const {test, afterEach} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {JSDOM} = require('jsdom');

const webRoot = join(__dirname, '../app/src/main/assets/web');
const opened = [];
afterEach(() => { for (const dom of opened.splice(0)) dom.window.close(); });
const tick = () => new Promise(resolve => setTimeout(resolve, 10));

function setup(overrides, native = () => undefined) {
  const dom = new JSDOM(readFileSync(join(webRoot, 'index.html'), 'utf8'), {
    url:'https://appassets.androidplatform.net/index.html', runScripts:'outside-only'
  });
  opened.push(dom);
  const w = dom.window, $ = id => w.document.getElementById(id), calls = [];
  const state = {
    ready:true, threadId:'original', permissions:'workspace-write', status:'Ready',
    workspace:{selected:false,key:''}, models:[{id:'gpt-test',isDefault:true}], messages:[],
    sessions:[{id:'original',title:'Original'}], projects:[], accounts:[],
    account:{type:'chatgpt',email:'me@example.test'}, phoneToolsAvailable:true, phoneToolsCurrent:true,
    phone:{connected:true,enabled:true}, ...overrides
  };
  w.matchMedia = () => ({matches:false, addEventListener(){}});
  w.requestAnimationFrame = callback => w.setTimeout(callback, 0);
  w.HTMLDialogElement.prototype.showModal = function(){this.setAttribute('open', '');};
  w.HTMLDialogElement.prototype.close = function(){this.removeAttribute('open');this.dispatchEvent(new w.Event('close'));};
  w.Native = {
    locale:() => JSON.stringify({choice:'en', systemLanguage:'en'}),
    postMessage(raw) {
      const call = JSON.parse(raw); calls.push(call);
      queueMicrotask(async () => {
        const result = native(call, w, state) ?? (call.action === 'state' ? state : {});
        w.mobileCodexEvent('response', {id:call.id, result:await result});
      });
    }
  };
  for (const file of ['translations.js', 'locale.js', 'ui-core.js', 'app.js'])
    w.eval(readFileSync(join(webRoot, file), 'utf8'));
  return {w, $, calls, state};
}

test('chat offers Android accessibility and native consent, then clears the setup hint', async () => {
  let cancel = true;
  const {w, $, state, calls} = setup({phone:{connected:false,enabled:false}}, call =>
    call.action === 'ui.phoneEnable' ? cancel ? {cancelled:true} : {connected:true,enabled:true} : undefined);
  await tick();
  const action = $('phone-chat-action');
  assert.equal(action.textContent, 'Open accessibility settings');
  action.click(); await tick();
  assert.equal(calls.filter(call => call.action === 'ui.phoneSettings').length, 1);
  assert.equal(calls.filter(call => call.action === 'ui.phoneEnable').length, 0);

  w.mobileCodexEvent('state', {...state, phone:{connected:true,enabled:false}});
  assert.equal(action.textContent, 'Enable phone control');
  action.click(); await tick();
  assert.equal($('phone-chat-help').hidden, false);
  assert.equal(action.textContent, 'Enable phone control');
  assert.equal(action.disabled, false);
  cancel = false;
  action.click(); await tick();
  assert.equal(calls.filter(call => call.action === 'ui.phoneEnable').length, 2);
  assert.equal($('phone-chat-help').hidden, true);
  assert.equal($('phone-stop-banner').hidden, false);
});

test('an old thread forks with its history and draft without sending it or changing the original', async () => {
  const {w, $, calls} = setup({phoneToolsAvailable:false,phoneToolsCurrent:false}, (call, w, state) => {
    if (call.action !== 'chat.fork') return undefined;
    const result = {...state, threadId:'forked', phoneToolsAvailable:true, phoneToolsCurrent:true,
      sessions:[...state.sessions,{id:'forked',title:'Original (fork)'}],
      messages:[{id:'history',role:'user',text:'Previous message'}]};
    w.mobileCodexEvent('state', result);
    return result;
  });
  await tick();
  const originalKey = 'draft:' + w.UiCore.draftKey('', 'original');
  assert.equal($('phone-chat-action').textContent, 'Continue with phone tools');
  $('prompt').value = 'Abre el editor y escribe hola';
  $('prompt').dispatchEvent(new w.Event('input'));
  $('phone-chat-action').click(); $('phone-chat-action').click(); await tick();
  const forks = calls.filter(call => call.action === 'chat.fork');
  assert.deepEqual(forks.map(call => call.args), [{expectedThreadId:'original',workspaceKey:'',id:'original',untilMessageId:''}]);
  assert.equal($('header-title').textContent, 'Original (fork)');
  assert.match($('messages').textContent, /Previous message/);
  assert.equal($('prompt').value, 'Abre el editor y escribe hola');
  assert.equal(w.localStorage.getItem(originalKey), $('prompt').value);
  assert.equal(w.localStorage.getItem('draft:' + w.UiCore.draftKey('', 'forked')), $('prompt').value);
  assert.equal(calls.some(call => call.action === 'chat.send'), false);
});

test('legacy tools and read-only state have distinct recovery actions', async () => {
  const {w, $, state, calls} = setup({phoneToolsCurrent:false});
  await tick();
  assert.match($('phone-chat-status').textContent, /Basic phone controls are available/);
  assert.equal($('phone-chat-action').textContent, 'Use the latest phone tools');
  w.mobileCodexEvent('state', {...state, permissions:'read-only'});
  assert.equal($('phone-chat-action').textContent, 'Permissions');
  $('phone-chat-action').click(); await tick();
  assert.equal($('options-dialog').open, true);
  assert.equal(calls.some(call => call.action === 'chat.fork'), false);
});

test('currently playing opens optional Android notification access settings', async () => {
  const {w, $, state, calls} = setup({});
  await tick();
  assert.equal($('phone-media-controls').hidden, true);
  w.mobileCodexEvent('state', {...state, mediaStatus:{accessGranted:false}});
  assert.equal($('phone-media-controls').hidden, false);
  assert.equal($('phone-media-status').textContent, 'Notification access is required.');
  $('phone-media-settings').click(); await tick();
  assert.equal(calls.filter(call => call.action === 'ui.mediaSettings').length, 1);
  w.mobileCodexEvent('state', {...state, mediaStatus:{accessGranted:true}});
  assert.equal($('phone-media-status').textContent, 'Notification access is on.');
  assert.equal($('phone-chat-help').hidden, true);
});

test('external integrations show status and delegate setup without collecting credentials or recording', async () => {
  const {w, $, state, calls} = setup({});
  await tick();
  assert.equal($('mail-integration').hidden, true);
  assert.equal($('music-integration').hidden, true);

  w.mobileCodexEvent('state', {...state, externalIntegrations:{
    mailConfigured:true, musicConfigured:false, microphoneGranted:false
  }});
  assert.equal($('mail-integration').hidden, false);
  assert.equal($('mail-integration-status').textContent, 'Configured');
  assert.equal($('music-integration').hidden, false);
  assert.equal($('music-integration-status').textContent, 'Not configured');
  assert.match($('mail-integration').textContent, /confirm each email/);
  assert.match($('music-integration').textContent, /short microphone recording to AudD/);
  assert.equal(w.document.querySelectorAll('#mail-integration :is(input,textarea), #music-integration :is(input,textarea)').length, 0);
  assert.equal($('phone-chat-help').hidden, true);
  assert.equal($('music-integration-microphone').hidden, false);
  const firstAction = calls.length;
  $('mail-integration-configure').click();
  $('music-integration-configure').click();
  $('music-integration-microphone').click();
  await tick();
  assert.deepEqual(calls.slice(firstAction).map(({action,args}) => ({action,args})), [
    {action:'ui.configureMail',args:{}}, {action:'ui.configureMusic',args:{}},
    {action:'ui.musicMicrophonePermission',args:{}}
  ]);

  w.mobileCodexEvent('state', {...state, externalIntegrations:{
    mailConfigured:false, musicConfigured:true, microphoneGranted:true
  }});
  assert.equal($('mail-integration-status').textContent, 'Not configured');
  assert.equal($('music-integration-status').textContent, 'Configured');
  assert.equal($('music-integration-microphone').hidden, true);
});

test('a pending fork cannot submit to the original or return a user from another chat', async () => {
  let finishFork;
  const response = new Promise(resolve => { finishFork = resolve; });
  const {w, $, state, calls} = setup({phoneToolsAvailable:false,phoneToolsCurrent:false},
    call => call.action === 'chat.fork' ? response : undefined);
  await tick();
  $('prompt').value = 'Escribe hola';
  $('prompt').dispatchEvent(new w.Event('input'));
  $('phone-chat-action').click();
  await tick();
  assert.equal($('send').disabled, true);
  $('composer').dispatchEvent(new w.Event('submit', {cancelable:true}));
  await tick();
  assert.equal(calls.some(call => call.action === 'chat.send'), false);

  const other = {...state, threadId:'elsewhere',phoneToolsAvailable:true,phoneToolsCurrent:true,
    sessions:[...state.sessions,{id:'elsewhere',title:'Other conversation'}]};
  w.mobileCodexEvent('state', other);
  $('prompt').value = 'Borrador independiente';
  $('prompt').dispatchEvent(new w.Event('input'));
  finishFork({...state,threadId:'forked',phoneToolsAvailable:true,phoneToolsCurrent:true});
  await tick();
  assert.equal($('header-title').textContent, 'Other conversation');
  assert.equal($('prompt').value, 'Borrador independiente');
  assert.equal(w.localStorage.getItem('draft:' + w.UiCore.draftKey('', 'forked')), 'Escribe hola');
});
