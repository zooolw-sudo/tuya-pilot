#!/usr/bin/env python3
"""
Test programu na komputer: uruchamia go tak jak użytkownik, z udawanymi urządzeniami w tle,
i sprawdza panel przez HTTP. Kończy się kodem 1 przy pierwszym błędzie.

Użycie: pc_panel.py PROGRAM [ARGUMENTY…]        np. pc_panel.py java -jar build/pc/jar/tuya-pilot.jar
        pc_panel.py --zostaw PROGRAM …          zostawia program i urządzenia włączone (podgląd w przeglądarce)
"""
import http.client
import json
import os
import re
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
KEY = '0123456789abcdef'
PORT = 47990
METER = {'16': True, '44': 'online', '101': 2435, '102': 522, '103': 246, '105': 1501852, '106': 19, '107': 49, '123': 1501852}
B = lambda code, w=True: {'code': code, 'type': 'Boolean', 'values': {}, 'writable': w}
I = lambda code, unit, scale, **k: {'code': code, 'type': 'Integer', 'values': dict(unit=unit, scale=scale, **k), 'writable': bool(k)}
DEVS = [  # id, nazwa, ip, wersja, kategoria, opis punktów, stan
    ('bfmeter0000000001', 'Licznik PC', '127.0.0.2', '3.5', 'zndb', {'16': B('switch')}, METER),
    ('bfplug00000000001', 'Pralka', '127.0.0.3', '3.3', 'cz', {'1': B('switch_1'), '19': I('cur_power', 'W', 1)}, {'1': True, '19': 5320}),
    ('bfgarage0000000001', 'Brama garażowa', '127.0.0.4', '3.4', 'ckmkzq', {'1': B('switch_1'), '3': B('doorcontact_state', False)}, {'1': False, '3': False}),
    ('bflamp00000000001', 'Lampa salon', '127.0.0.5', '3.5', 'dj',
     {'20': B('switch_led'), '21': {'code': 'work_mode', 'type': 'Enum', 'values': {'range': ['white', 'colour']}, 'writable': True},
      '22': I('bright_value_v2', '', 0, min=10, max=1000), '23': I('temp_value_v2', '', 0, min=0, max=1000),
      '24': {'code': 'colour_data_v2', 'type': 'Json', 'values': {}, 'writable': True}},
     {'20': True, '21': 'white', '22': 650, '23': 300, '24': '000003e803e8'}),
]


def check(ok, what):
    print(('✓ ' if ok else '✗ ') + what, flush=True)
    if not ok:
        raise SystemExit(1)


def http_call(method, path, body=None, **headers):
    c = http.client.HTTPConnection('127.0.0.1', PORT, timeout=30)
    c.request(method, path, body, {k.replace('_', '-'): v for k, v in headers.items()})
    r = c.getresponse()
    return r.status, r.read().decode('utf-8'), r


def wait_up(seconds=40):
    for _ in range(seconds * 4):
        try:
            if http_call('GET', '/ping')[1] == 'tuya-pilot':
                return True
        except OSError:
            time.sleep(0.25)
    return False


def start_page():
    s, html, r = http_call('GET', '/')
    check(s == 200 and r.getheader('X-Frame-Options') == 'DENY', 'strona się otwiera i nie da się jej osadzić w innej')
    return html, json.loads(re.search(r'window\.__PC=(.*?);</script>', html).group(1))


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    cmd = sys.argv[1:]
    keep = cmd[0] == '--zostaw'
    if keep:
        cmd = cmd[1:]
    procs = []
    data = tempfile.mkdtemp(prefix='tuya-pilot-')
    args = cmd + ['--w-tle', '--bez-ikony', '--port', str(PORT), '--dane', data]
    try:
        for id_, _, ip, ver, _, _, state in DEVS:
            p = subprocess.Popen([sys.executable, '-I', os.path.join(HERE, 'fake_device.py'), '--id', id_, '--key', KEY, '--host', ip,
                                  '--port', '6668', '--version', ver, '--state', json.dumps(state)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            procs.append(p)
            check(p.stdout.readline().strip() == b'READY', 'udawane urządzenie ' + ver)
        app = subprocess.Popen(args)
        procs.append(app)
        check(wait_up(), 'program wstał')
        html, init = start_page()
        check('</script' not in json.dumps(init) and html.index('pc.js') < html.index('NATIVE = window.Tuya'), 'most ładuje się przed stroną')
        tok = {'X_Tuya_Pilot': init['token']}

        def api(method, *a, **h):
            s, t, _ = http_call('POST', '/api', json.dumps({'method': method, 'args': list(a)}), **{**tok, **h})
            return s, json.loads(t) if s == 200 else t

        check(http_call('POST', '/api', '{"method":"sync"}')[0] == 403, 'bez żetonu: odmowa')
        check(api('sync', Origin='http://zla-strona.example')[0] == 403, 'polecenie z obcej strony: odmowa')
        check(http_call('GET', '/', Host='zla-strona.example:%d' % PORT)[0] == 403, 'obca nazwa hosta: odmowa')

        devs = [dict(id=i, name=n, key=KEY, ip=ip, version=v, category=c, mapping=m, kind='auto', garageMode='two') for i, n, ip, v, c, m, _ in DEVS]
        rev = init['rev']
        s, r = api('save', 'devices', json.dumps(devs), rev)
        check(r['result']['ok'] and r['rev'] > rev, 'zapis urządzeń')
        check(api('save', 'devices', '[]', rev)[1]['result']['kind'] == 'CONFLICT', 'stara karta nie nadpisuje nowszych danych')
        for d in devs:
            r = api('status', json.dumps(d))[1]['result']
            check(r['ok'] and len(r['data']['dps']) > 1, 'odczyt: ' + d['name'] + ' ' + d['version'])
        for d, dp in ((devs[1], '1'), (devs[3], '20')):
            for v in (False, True):
                api('set', json.dumps(d), json.dumps({dp: v}))
                check(api('status', json.dumps(d))[1]['result']['data']['dps'][dp] is v, '%s: %s' % (d['name'], 'włączenie' if v else 'wyłączenie'))
        r = api('status', json.dumps(dict(devs[1], ip='127.0.0.99')))[1]['result']
        check(not r['ok'] and r['kind'] in ('UNREACHABLE', 'TIMEOUT'), 'brak urządzenia: czytelny błąd')

        # licznik: opis punktów KWS dopisuje strona, tu robimy to za nią
        devs[0]['mapping'].update({'103': I('power_a', 'W', 1), '105': I('energy_forword_a', 'kWh', 3)})
        rev = api('sync')[1]['rev']
        api('save', 'devices', json.dumps(devs), rev)
        r = api('meterRead')[1]
        check(r['result']['ok'] and abs(r['result']['data']['power'] - 24.6) < 0.01, 'licznik: 24,6 W')
        check(abs(r['histories'][0]['last'] - 1501.852) < 0.001, 'historia: stan licznika zapisany')
        old = {'id': DEVS[0][0], 'name': 'Licznik PC', 'days': {'2026-12-29': 14.58, '2026-12-30': 16.82}, 'est': {}}
        r = api('importHistory', json.dumps(old))[1]
        check(r['result']['data'] == 2 and r['histories'][0]['days']['2026-12-30'] == 16.82, 'historia z telefonu dołączona')

        if init['autostart'] is not None:  # tylko paczka dla Windows
            check(api('autostart', True)[1]['result'].get('data') is True and start_page()[1]['autostart'] is True, 'autostart włączony')
            print(subprocess.run(['reg', 'query', r'HKCU\Software\Microsoft\Windows\CurrentVersion\Run', '/v', 'Tuya Pilot'], capture_output=True, text=True).stdout.strip())
            check(api('autostart', False)[1]['result'].get('data') is False, 'autostart wyłączony')

        second = subprocess.run(args, timeout=40)
        check(second.returncode == 0 and app.poll() is None, 'drugie uruchomienie nie tworzy drugiego programu')
        if keep:
            print('Panel: http://127.0.0.1:%d/  (Ctrl+C kończy)' % PORT, flush=True)
            time.sleep(100000)
        api('quit')
        app.wait(20)
        check(True, 'program zamyka się z panelu')
        app = subprocess.Popen(args)
        procs.append(app)
        check(wait_up(), 'ponowne uruchomienie')
        init = start_page()[1]
        plug = [h for h in init['histories'] if h['id'] == 'bfplug00000000001']
        check(len(plug) == 1 and plug[0].get('calc') is True and plug[0]['last'] > 0, 'gniazdo z pomiarem: zużycie liczone z mocy')
        check(len(json.loads(init['store']['devices'])) == 4 and init['histories'][0]['days']['2026-12-29'] == 14.58, 'dane przetrwały ponowne uruchomienie')
        tok['X_Tuya_Pilot'] = init['token']
        api('quit')
        app.wait(20)
        print('Wszystko działa')
    finally:
        for p in procs:
            p.kill()


if __name__ == '__main__':
    main()
