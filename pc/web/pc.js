/* Most „Tuya” dla komputera: te same funkcje, które na telefonie daje MainActivity, tylko przez lokalny serwer.
   Ładuje się przed skryptem strony, a dane startowe (window.__PC) wpisuje w stronę serwer. */
(function(){
'use strict';
var S = window.__PC, rev = S.rev, saving = 0, chain = Promise.resolve(), leaving = false, down = false;
document.documentElement.classList.add('pc');

function reload(){ if (!leaving) { leaving = true; location.reload(); } }
/* przeładowanie nie może przerwać wpisywania ani przytrzymania przycisku bramy */
function idle(){ return !document.querySelector('.sheet:not([hidden]),.hold.holding,input[type=range]:active'); }

function api(method, args){
  return fetch('api', {method:'POST', headers:{'Content-Type':'application/json', 'X-Tuya-Pilot':S.token}, body:JSON.stringify({method:method, args:args || []})}).then(function(r){
    if (r.status === 403) { reload(); throw new Error('Program uruchomił się ponownie, odświeżam panel.'); }   // nowe uruchomienie ma nowy żeton
    if (!r.ok) return r.text().then(function(t){ throw new Error(t || 'Błąd programu'); });
    return r.json();
  }, function(){ online(false); throw new Error('Program Tuya Pilot na tym komputerze nie działa. Uruchom go ponownie.'); }).then(function(d){
    online(true);
    S.net = d.net; S.histories = d.histories;
    if (d.rev > rev && !saving && method !== 'save' && idle()) reload();   // zmiana z innej karty
    return d;
  });
}
function failed(e){ return {ok:false, kind:'OFFLINE', error:e.message}; }
function online(ok){
  if (down === !ok || leaving) return;
  down = !ok;
  var b = document.getElementById('pcDown');
  if (!b) { b = document.createElement('div'); b.id = 'pcDown'; b.setAttribute('role', 'alert'); b.textContent = 'Program Tuya Pilot nie działa. Uruchom go ponownie, a panel sam się połączy.'; document.body.appendChild(b); }
  b.hidden = ok;
}
function asyncCall(method){
  return function(id){
    api(method, Array.prototype.slice.call(arguments, 1)).then(function(d){ return d.result; }, failed).then(function(r){ window.__tuya(id, r); });
  };
}
function download(text, name){
  var a = document.createElement('a'), u = URL.createObjectURL(new Blob([text], {type:'application/json'}));
  a.href = u; a.download = name; document.body.appendChild(a); a.click(); a.remove();
  setTimeout(function(){ URL.revokeObjectURL(u); }, 10000);
}

window.Tuya = {
  pc: true,
  load: function(k){ var v = S.store[k]; return v == null ? null : v; },
  save: function(k, v){
    if (v == null) delete S.store[k]; else S.store[k] = v;
    saving++;
    // zapisy idą po kolei, bo każdy podaje numer poprzedniego
    chain = chain.then(function(){ return api('save', [k, v == null ? null : v, rev]); }).then(function(d){
      saving--;
      if (d.result.ok) rev = d.rev; else reload();
    }, function(){ saving--; });
  },
  netInfo: function(){ return JSON.stringify(S.net); },
  meterHistories: function(){ return JSON.stringify(S.histories || []); },
  version: function(){ return S.version + ' na komputer'; },
  openUrl: function(u){ window.open(u, '_blank', 'noopener'); },
  openTailscale: function(){ window.open('https://tailscale.com/download/windows', '_blank', 'noopener'); },
  share: function(t){
    var diag = false; try{ diag = !!JSON.parse(t).app; }catch(e){}
    download(t, diag ? 'tuya-pilot-diagnostyka.json' : 'tuya-pilot-kopia.json');
  }
};
['status','set','detect','scan','cloudImport','meterRead','meterBackfill','importHistory'].forEach(function(m){ window.Tuya[m] = asyncCall(m); });

/* zmiany z innej karty i powrót programu po ponownym uruchomieniu */
setInterval(function(){ if (!document.hidden || down) api('sync').catch(function(){}); }, 15000);

document.addEventListener('keydown', function(e){ if (e.key === 'Escape' && window.__back) window.__back(); });

/* ustawienia, które mają sens tylko na komputerze */
document.addEventListener('DOMContentLoaded', function(){
  function $(id){ return document.getElementById(id); }
  var w = $('wDev').closest('.panel');
  w.querySelector('h3').textContent = 'Licznik energii';
  w.querySelector('p').textContent = 'Program czyta urządzenia z pomiarem co 5 minut, także gdy panel jest zamknięty, i zapisuje zużycie. Cena jest potrzebna do liczenia kosztu.';
  $('wPin').hidden = true;
  $('backupBtn').textContent = 'Zapisz kopię'; $('diagBtn').textContent = 'Zapisz diagnostykę';

  // kopia z telefonu jako plik
  var row = $('pasteGo').parentNode, pick = document.createElement('input'), btn = document.createElement('button');
  pick.type = 'file'; pick.accept = '.json,.txt,application/json,text/plain'; pick.hidden = true;
  btn.className = 'btn'; btn.textContent = 'Wybierz plik'; btn.onclick = function(){ pick.click(); };
  pick.onchange = function(){ var f = pick.files[0]; if (f) f.text().then(function(t){ $('pasteText').value = t; $('pasteGo').click(); }); pick.value = ''; };
  row.appendChild(btn); row.appendChild(pick);

  var p = document.createElement('section'); p.className = 'panel';
  p.innerHTML = '<h3>Program na komputerze</h3><p>Działa w tle i zapisuje zużycie. Panel otworzysz ikoną Tuya Pilot obok zegara albo pod adresem <b>' + location.origin + '</b>, dostępnym tylko z tego komputera.</p>' +
    '<label class="chk" id="pcAutoRow"><input type="checkbox" id="pcAuto"> Uruchamiaj razem z Windows</label><div class="actions"><button class="btn small" id="pcQuit">Zamknij program</button></div><p id="pcMsg" hidden></p>';
  $('ver').parentNode.insertBefore(p, $('ver'));
  $('pcAutoRow').hidden = S.autostart == null; $('pcAuto').checked = !!S.autostart;
  function say(t){ $('pcMsg').textContent = t; $('pcMsg').hidden = false; }
  $('pcAuto').onchange = function(){
    var c = this, want = c.checked; c.disabled = true;
    api('autostart', [want]).then(function(d){ return d.result; }, failed).then(function(r){ c.disabled = false; if (!r.ok) { c.checked = !want; say(r.error); } });
  };
  $('pcQuit').onclick = function(){ api('quit').then(function(){ say('Program został zamknięty. Możesz zamknąć tę kartę.'); }, function(e){ say(e.message); }); };
});
})();
