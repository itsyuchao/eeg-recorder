#!/usr/bin/env python3
"""
Export an EEG Recorder session (pulled from the phone) to BrainVision (.vhdr/.vmrk/.eeg).

    python tools/eeg_export.py <session folder> [--out <folder>]

One BrainVision file set per recording (R01, R02, ...): all its 5-minute EEG chunks joined in order.
Markers in the .vmrk:
  - Stimulus "S  n"   : triggers (TimeMarkers sent by the vendor app), at their sample
  - Comment           : phone start/end marker (impedance length), gaps, how the recording ended
Next to them: <session>_export.json (per recording: times, samples, gaps, triggers, raw marker impedances,
checks) plus copies of the phone's session.json and events.log.

Nothing is changed or resampled: samples are written exactly in the order received (volts -> µV, float32,
as the desktop's export). Missing samples are NOT filled in, so the file should line up with the
desktop's own export; each gap is marked with a Comment instead.

Needs: numpy, pybv (no protobuf package: the few message fields used are decoded here).
"""
import argparse
import datetime as dt
import json
import re
import shutil
import sys
from pathlib import Path

import numpy as np

pybv = None  # imported in main()

# ---------------------------------------------------------------- minimal protobuf reading

def _varint(b, i):
    result = shift = 0
    while True:
        c = b[i]
        i += 1
        result |= (c & 0x7F) << shift
        shift += 7
        if c < 0x80:
            return result, i


def _fields(b):
    """Yields (field number, value): int for varint/fixed, bytes for length-delimited."""
    i, n = 0, len(b)
    while i < n:
        key, i = _varint(b, i)
        field, wire = key >> 3, key & 7
        if wire == 0:
            v, i = _varint(b, i)
        elif wire == 1:
            v, i = int.from_bytes(b[i:i + 8], 'little'), i + 8
        elif wire == 5:
            v, i = int.from_bytes(b[i:i + 4], 'little'), i + 4
        elif wire == 2:
            ln, i = _varint(b, i)
            v, i = b[i:i + ln], i + ln
        else:
            raise ValueError(f'unsupported wire type {wire}')
        yield field, v


def _signed32(v):
    v &= 0xFFFFFFFFFFFFFFFF
    return v - (1 << 64) if v >= 1 << 63 else v


def read_messages(path):
    """Length-delimited messages (protobuf writeDelimitedTo). Returns (messages, truncated tail?)."""
    b = path.read_bytes()
    out, i = [], 0
    while i < len(b):
        try:
            ln, j = _varint(b, i)
        except IndexError:
            return out, True
        if j + ln > len(b):
            return out, True  # file cut off (e.g. a crash): keep everything before it
        out.append(b[j:j + ln])
        i = j + ln
    return out, False


def _timestamp_ns(b):
    f = dict(_fields(b))
    return f.get(1, 0) * 1_000_000_000 + f.get(2, 0)


def parse_frame(b):
    """AmplifierFrame: FrameType=2, Impedance=3, Start=4, Matrix=6 {Cols=1, Rows=2, Data=3}, TimeMarkers=7."""
    frame = {'type': 0, 'start_ns': None, 'data': None, 'markers': [], 'impedance': None}
    for field, v in _fields(b):
        if field == 2:
            frame['type'] = v
        elif field == 4:
            frame['start_ns'] = _timestamp_ns(v) or None
        elif field == 6:
            m = {}
            for f, x in _fields(v):
                m[f] = x
            cols, rows = m.get(1, 0), m.get(2, 0)
            data = np.frombuffer(m.get(3, b''), '<f8')
            if data.size != rows * cols:
                raise ValueError(f'matrix has {data.size} values, expected {rows}x{cols}')
            frame['data'] = data.reshape(rows, cols)  # index = channel + sample * cols
        elif field == 7:
            t = dict(_fields(v))
            frame['markers'].append((_timestamp_ns(t[1]) if 1 in t else None, _signed32(t.get(2, 0))))
        elif field == 3:
            # The vendor app's own variant: repeated { Value = 1, ChannelState = 2 } (64 channels, then ref, ground).
            frame['impedance'] = [
                [dict(_fields(x)).get(1, 0), dict(_fields(x)).get(2, 0)] for f, x in _fields(v) if f == 1
            ]
    return frame

# ---------------------------------------------------------------- session folder

EEG_FILE = re.compile(r'_R(\d+)_eeg_(\d+)\.pb(\.recovered|\.part)?$')
MARKER_FILE = re.compile(r'_R(\d+)_imp-(start|end)\.pb(\.recovered|\.part)?$')


def find_recordings(folder):
    recs = {}
    for p in sorted(folder.iterdir()):
        if m := EEG_FILE.search(p.name):
            recs.setdefault(int(m[1]), {'eeg': [], 'imp-start': None, 'imp-end': None})['eeg'].append((int(m[2]), p))
        elif m := MARKER_FILE.search(p.name):
            recs.setdefault(int(m[1]), {'eeg': [], 'imp-start': None, 'imp-end': None})[f'imp-{m[2]}'] = p
    for r in recs.values():
        r['eeg'] = [p for _, p in sorted(r['eeg'])]
    return dict(sorted(recs.items()))


def iso(ns):
    return dt.datetime.fromtimestamp(ns / 1e9, dt.timezone.utc).isoformat(timespec='microseconds').replace('+00:00', 'Z')


def clean(text):
    """BrainVision marker lines are comma-separated: no commas in descriptions."""
    return str(text).replace(',', ';')


def export_recording(n, files, info, session_id, out_dir):
    rate = float((info.get('settings') or {}).get('rate') or 0)
    active = (info.get('settings') or {}).get('activeChannels') or []
    report = {'recording': f'R{n:02d}', 'sourceFiles': [p.name for p in files['eeg']], 'warnings': []}
    warn = report['warnings'].append

    # 1. Read all EEG frames in file order.
    blocks, starts, rows, markers = [], [], [], []
    for p in files['eeg']:
        msgs, truncated = read_messages(p)
        if truncated:
            warn(f'{p.name}: last message cut off (app stopped while writing); everything before it is used')
        for b in msgs:
            fr = parse_frame(b)
            if fr['type'] != 0 or fr['data'] is None or fr['data'].shape[0] == 0:
                continue
            if blocks and fr['data'].shape[1] != blocks[0].shape[1]:
                raise SystemExit(f'R{n:02d}: channel count changed inside the recording ({p.name})')
            blocks.append(fr['data'])
            starts.append(fr['start_ns'])
            rows.append(fr['data'].shape[0])
            markers.extend((t, code, len(blocks) - 1) for t, code in fr['markers'])
    if not blocks:
        warn('no EEG frames: nothing exported')
        return report
    offsets = np.concatenate([[0], np.cumsum(rows)[:-1]])
    total = int(sum(rows))
    n_ch = blocks[0].shape[1]

    if rate <= 0:  # no session.json: estimate from the amplifier timestamps
        known = [s for s in starts if s is not None]
        rate = (total - rows[-1]) / ((known[-1] - known[0]) / 1e9)
        rate = min([250, 256, 500, 512, 1000, 1024, 2000, 2048, 4000, 4096, 8000, 8192, 16000, 16384],
                   key=lambda r: abs(r - rate))
        warn(f'sampling rate not in session.json; estimated {rate} Hz from timestamps')
    period_ns = 1e9 / rate

    # 2. Gaps: each frame's amplifier time vs. where the previous frame ended.
    gaps = []
    for k in range(1, len(blocks)):
        if starts[k] is None or starts[k - 1] is None:
            continue
        diff = starts[k] - (starts[k - 1] + rows[k - 1] * period_ns)
        if abs(diff) > 1.5 * period_ns:
            gaps.append({'sample': int(offsets[k]), 'time': iso(starts[k]),
                         'ms': round(diff / 1e6, 3), 'missingSamples': int(round(diff / period_ns))})

    # 3. Channel names: amplifier channel numbers from session.json (0-based), in column order.
    if len(active) == n_ch:
        names = [f'Ch{c}' for c in active]
        report['channelNames'] = 'Ch<amplifier channel number, 0-based> (from session.json activeChannels)'
    else:
        names = [f'Col{c + 1}' for c in range(n_ch)]
        report['channelNames'] = 'Col<column 1..N> (session.json has no activeChannels list for this recording)'

    # 4. Markers, at their sample (0-based here; pybv writes the 1-based .vmrk position).
    events = []

    def note(sample, kind_, desc):
        events.append({'onset': int(sample), 'duration': 1, 'type': kind_, 'description': desc})

    sm, em = info.get('startMarker') or {}, info.get('endMarker') or {}
    kind = lambda m: '' if m.get('kind') == 'marker' else f" ({m.get('kind')})"
    note(0, 'Comment', clean(f"phone start marker: impedance {sm['impedanceMs'] / 1000:.3f} s{kind(sm)}" if sm
                             else 'phone start (no start marker info)'))
    for g in gaps:
        note(g['sample'], 'Comment', clean(f"phone gap: {g['missingSamples']} samples ({g['ms']} ms) missing"))
    triggers = []
    for t, code, k in markers:
        s = int(offsets[k]) if t is None or starts[k] is None else int(offsets[k] + round((t - starts[k]) / period_ns))
        s = min(max(s, 0), total - 1)
        triggers.append({'sample': s, 'time': iso(t) if t else None, 'code': code})
        if code >= 0:
            note(s, 'Stimulus', int(code))  # pybv writes "S  n"
        else:
            note(s, 'Comment', f'trigger {code}')
    end_text = (f"phone end marker: impedance {em['impedanceMs'] / 1000:.3f} s{kind(em)}" if em
                else f"phone end without end marker: {info.get('endReason', 'unknown (app stopped?)')}")
    note(total - 1, 'Comment', clean(end_text))

    # 5. Write with pybv (volts -> µV, float32, like the desktop's export) and read the files back to check.
    data = np.concatenate(blocks).T  # (channels, samples), volts
    del blocks
    base = f'{session_id}_R{n:02d}'
    meas_date = dt.datetime.fromtimestamp(starts[0] / 1e9, dt.timezone.utc) if starts[0] else None
    pybv.write_brainvision(data=data, sfreq=rate, ch_names=names, fname_base=base, folder_out=str(out_dir),
                           overwrite=True, events=events, resolution=1.0, unit='µV', fmt='binary_float32',
                           meas_date=meas_date)
    vhdr = out_dir / f'{base}.vhdr'

    stored = np.memmap(out_dir / f'{base}.eeg', dtype='<f4', mode='r')
    ok_shape = bool(stored.size == total * n_ch)
    max_err = 0.0
    if ok_shape:
        stored = stored.reshape(total, n_ch)  # multiplexed: one row per sample
        step = max(1, 2_000_000 // n_ch)  # compare in blocks, so long recordings don't need twice the memory
        for a in range(0, total, step):
            b = min(total, a + step)
            max_err = max(max_err, float(np.max(np.abs(stored[a:b].T * 1e-6 - data[:, a:b]))))
    del stored
    got = sorted((ln.split('=', 1)[1].split(',')[0], int(ln.split(',')[2]) - 1)  # (type, 0-based sample)
                 for ln in vhdr.with_suffix('.vmrk').read_text(encoding='utf-8').splitlines()
                 if ln.startswith('Mk') and 'New Segment' not in ln)  # pybv adds "New Segment" (start date) itself
    ok_markers = got == sorted((e['type'], e['onset']) for e in events)  # same markers at the same samples
    tol = max(1e-6, float(np.max(np.abs(data))) * 1.2e-7)  # float32 rounding of µV values
    if not (ok_shape and ok_markers and max_err <= tol):
        warn(f'READ-BACK CHECK FAILED: shape ok={ok_shape}, markers ok={ok_markers}, max error {max_err:.3g} V')

    # 6. Marker impedances (raw vendor values: 64 channels, then reference and ground; unit not documented).
    imp = {}
    for kind_ in ('imp-start', 'imp-end'):
        if files[kind_]:
            frames = [parse_frame(b) for b in read_messages(files[kind_])[0]]
            imp[kind_] = {'file': files[kind_].name, 'frames': len(frames),
                          'values': next((f['impedance'] for f in frames if f['impedance']), None)}

    report.update({
        'files': [vhdr.name, vhdr.with_suffix('.vmrk').name, vhdr.with_suffix('.eeg').name],
        'samplingRate': rate, 'channels': n_ch, 'activeChannels': active or None,
        'samples': total, 'durationSeconds': round(total / rate, 3),
        'firstSampleTime': iso(starts[0]) if starts[0] else None,
        'lastSampleTime': iso(starts[-1] + (rows[-1] - 1) * period_ns) if starts[-1] else None,
        'frames': len(rows), 'gaps': gaps, 'triggers': triggers,
        'startMarker': sm or None, 'endMarker': em or None, 'endReason': info.get('endReason'),
        'phoneSamplesInSessionJson': info.get('samples'),
        'readBackCheck': {'maxAbsErrorVolts': max_err, 'float32ToleranceVolts': tol, 'shapeOk': ok_shape, 'markersOk': ok_markers},
        'markerImpedances': imp,
    })
    if info.get('samples') is not None and info['samples'] != total:
        warn(f"session.json says {info['samples']} samples, files hold {total} (app stopped before updating it?)")
    return report


def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    ap.add_argument('session', type=Path, help='session folder pulled from the phone')
    ap.add_argument('--out', type=Path, help='output folder (default: <session>/brainvision)')
    args = ap.parse_args()

    global pybv
    try:
        import pybv  # imported here so --help works anywhere
    except ImportError:
        sys.exit('pybv is missing: pip install -r tools/requirements.txt')

    folder = args.session.resolve()
    # The session ID comes from the files, not the folder name (the folder may have been renamed).
    found = sorted(folder.glob('*_session.json'))
    session_id = found[0].name[:-len('_session.json')] if found else folder.name
    out_dir = (args.out or folder / 'brainvision').resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    sj = folder / f'{session_id}_session.json'
    session = json.loads(sj.read_text()) if sj.exists() else {}
    if not session:
        print(f'WARNING: no session.json in {folder}: rate, channel numbers and marker info will be missing')
    by_n = {r.get('n'): r for r in session.get('recordings', [])}
    recs = find_recordings(folder)
    if not recs:
        sys.exit(f'no recordings (*_R<N>_eeg_<NNN>.pb) found in {folder}')

    reports = []
    for n, files in recs.items():
        print(f'R{n:02d}: {len(files["eeg"])} EEG file(s) ...', flush=True)
        r = export_recording(n, files, by_n.get(n, {}), session_id, out_dir)
        reports.append(r)
        if 'samples' in r:
            print(f"     {r['samples']} samples = {r['durationSeconds']} s at {r['samplingRate']:g} Hz, "
                  f"{r['channels']} channels, gaps {len(r['gaps'])}, triggers {len(r['triggers'])} -> {r['files'][0]}")
        for w in r['warnings']:
            print(f'     WARNING: {w}')

    for name in (f'{session_id}_session.json', f'{session_id}_events.log'):
        if (folder / name).exists():
            shutil.copy2(folder / name, out_dir / name)
    (out_dir / f'{session_id}_export.json').write_text(json.dumps({
        'session': session_id, 'source': str(folder),
        'exportedAt': dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds'),
        'tool': 'tools/eeg_export.py', 'pybv': pybv.__version__, 'recordings': reports,
    }, indent=2))
    print(f'done: {out_dir}')
    return 1 if any(r['warnings'] for r in reports) else 0


if __name__ == '__main__':
    sys.exit(main())
