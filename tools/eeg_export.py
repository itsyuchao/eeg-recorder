#!/usr/bin/env python3
"""
Export an EEG Recorder session (pulled from the phone) to BrainVision (.vhdr/.vmrk/.eeg).

    python tools/eeg_export.py <session folder> [--out <folder>]

One BrainVision file set per recording (R01, R02, ...): all its 5-minute EEG chunks joined in order.
The .vmrk follows the layout of the desktop's own export (checked against its files, 2026-12-22):
  - Stimulus,s<code>   : triggers (TimeMarkers sent by the vendor app)
  - Marker,Impedance   : the start and end impedance checks
  - New Segment        : start of the file and, after a gap, the first sample that follows; with the amplifier's own
                         timestamp (UTC, not converted; the desktop writes local time)
Positions copy the desktop too: triggers and Impedance count samples from 0, New Segment from 1 (BrainVision itself
counts all of them from 1, so readers such as MNE place triggers 1 sample early, in both exports alike).
Gap lengths and how a recording ended are printed, not written to the .vmrk.
Channel names come from channels.csv next to this script (amplifier channel number, counted from 0 -> name): the only
layout in use, 63 EEG + EOG + 6 bipolar = 70 channels. Anything else than exactly these 70 stops the export with an error.
One <session>_impedance.csv per session: a row per channel (named as in the .vhdr) plus REF and GND, and the columns
R01_start, R01_end, R02_start, ... (empty = no such check). A check with several readings gets extra columns (R01_end_2).
Values are exactly as the vendor app sends them; it does not document the unit.

This is a plain copy of what the amplifier sent; any interpretation (time zones, splitting into runs, repairing gaps)
belongs downstream. Nothing is changed or resampled: samples are written exactly in the order received (volts -> µV, float32,
as the desktop's export). Missing samples are NOT filled in, so the file should line up with the
desktop's own export; each gap is marked with a New Segment instead.

Needs: numpy, pybv (no protobuf package: the few message fields used are decoded here).
"""
import argparse
import csv
import datetime as dt
import json
import re
import sys
from pathlib import Path

import numpy as np

pybv = None  # imported in main()
CHANNELS_CSV = Path(__file__).with_name('channels.csv')
N_CHANNELS, N_CAP = 70, 64  # 64 cap channels (63 EEG + EOG), then 6 bipolar


def load_channel_names():
    """The channel names in amplifier order (0, 1, 2, ...)."""
    with open(CHANNELS_CSV, newline='', encoding='utf-8-sig') as f:  # utf-8-sig: also fine after saving in Excel
        rows = [(int(r['amplifier_channel']), r['name'].strip()) for r in csv.DictReader(f)]
    names = [name for _, name in rows]
    if [c for c, _ in rows] != list(range(N_CHANNELS)) or len(set(names)) != N_CHANNELS or any(not v or ',' in v for v in names):
        sys.exit(f'ERROR: {CHANNELS_CSV} must list amplifier channels 0-{N_CHANNELS - 1} in order, with unique names without commas')
    return names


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
            # The vendor app's own variant: channels = 1, reference = 2, ground = 3, each repeated { Value = 1, state = 2 }.
            values = {1: [], 2: [], 3: []}
            for f, x in _fields(v):
                if f in values:
                    values[f].append(dict(_fields(x)).get(1, 0))
            frame['impedance'] = values
    return frame

# ---------------------------------------------------------------- session folder

EEG_FILE = re.compile(r'_R(\d+)_eeg_(\d+)\.pb(\.recovered|\.part)?$')
MARKER_FILE = re.compile(r'_R(\d+)_imp-(start|end)\.pb(\.recovered|\.part)?$')


def find_recordings(folder):
    """Recording number -> {'eeg': its EEG files in order, 'start' / 'end': impedance file or None}."""
    recs = {}
    for p in sorted(folder.iterdir()):
        if m := EEG_FILE.search(p.name):
            recs.setdefault(int(m[1]), {'eeg': [], 'start': None, 'end': None})['eeg'].append((int(m[2]), p))
        elif m := MARKER_FILE.search(p.name):
            recs.setdefault(int(m[1]), {'eeg': [], 'start': None, 'end': None})[m[2]] = p
    for r in recs.values():
        r['eeg'] = [p for _, p in sorted(r['eeg'])]
    return dict(sorted(recs.items()))


def write_impedance_csv(recs, path, ch_names):
    """One table per session: channels as rows, each recording's start and end check as columns."""
    columns, channels, others = {}, {}, {}  # dicts used as ordered sets of row names
    for n, files in recs.items():
        for when in ('start', 'end'):
            col = f'R{n:02d}_{when}'
            columns[col] = {}
            frames = [parse_frame(b)['impedance'] for b in read_messages(files[when])[0]] if files[when] else []
            for k, imp in enumerate([f for f in frames if f and any(f.values())], 1):
                if [len(imp[f]) for f in (1, 2, 3)] != [N_CAP, 1, 1]:
                    sys.exit(f'ERROR: {files[when].name}: expected {N_CAP} channel, 1 reference and 1 ground impedance, '
                             f'got {len(imp[1])}, {len(imp[2])}, {len(imp[3])}')
                names = ch_names[:N_CAP]
                ref_gnd = ['REF', 'GND']  # their own fields in the vendor's Impedances message
                channels.update(dict.fromkeys(names))
                others.update(dict.fromkeys(ref_gnd))
                columns[col if k == 1 else f'{col}_{k}'] = dict(zip(names + ref_gnd, imp[1] + imp[2] + imp[3]))
    if not channels and not others:
        return False
    with open(path, 'w', newline='', encoding='utf-8') as f:
        w = csv.writer(f)
        w.writerow(['channel', *columns])
        for name in [*channels, *others]:
            w.writerow([name, *(c.get(name, '') for c in columns.values())])
    return True


def segment_date(ns):
    """BrainVision date (yyyymmddhhmmss + microseconds): the amplifier's own timestamp (UTC), not converted."""
    us = ns // 1000
    return f'{dt.datetime.fromtimestamp(us // 1_000_000, dt.timezone.utc):%Y%m%d%H%M%S}{us % 1_000_000:06d}'


def write_vmrk(path, eeg_name, markers):
    """markers: (type, description, position as written, date or None), in file order."""
    lines = ['BrainVision Data Exchange Marker File, Version 1.0', '; Data created by EEG Recorder (eeg_export.py)', '',
             '[Common Infos]', f'DataFile={eeg_name}', '', '[Marker Infos]',
             '; Each entry: Mk<Marker number>=<Type>,<Description>,<Position in data points>,',
             '; <Size in data points>, <Channel number (0 = marker is related to all channels)>',
             '; Fields are delimited by commas, some fields might be omitted (empty).',
             '; Commas in type or description text are coded as "\\1".']
    for i, (kind, desc, pos, date) in enumerate(markers, 1):
        lines.append(f'Mk{i}={kind},{desc},{pos},1,0' + (f',{date}' if date else ''))
    path.write_bytes(('\r\n'.join(lines) + '\r\n').encode('utf-8'))


def export_recording(n, files, info, session_id, out_dir, names):
    rate = float((info.get('settings') or {}).get('rate') or 0)
    active = (info.get('settings') or {}).get('activeChannels')
    if active and active != list(range(N_CHANNELS)):
        sys.exit(f'ERROR: R{n:02d}: session.json lists amplifier channels {active}, expected 0-{N_CHANNELS - 1}')
    report = {'warnings': []}
    warn = report['warnings'].append

    # 1. Read all EEG frames in file order.
    blocks, starts, rows, markers, skipped = [], [], [], [], 0
    for p in files['eeg']:
        msgs, truncated = read_messages(p)
        if truncated:
            warn(f'{p.name}: last message cut off (app stopped while writing); everything before it is used')
        for b in msgs:
            fr = parse_frame(b)
            if fr['type'] != 0 or fr['data'] is None or fr['data'].shape[0] == 0:
                skipped += 1
                for t, code in fr['markers']:
                    warn(f'{p.name}: trigger {code} at {segment_date(t) if t else "unknown time"} is in a frame without '
                         'EEG samples; not in the .vmrk')
                continue
            if fr['data'].shape[1] != N_CHANNELS:
                sys.exit(f"ERROR: {p.name}: {fr['data'].shape[1]} channels, expected {N_CHANNELS}")
            blocks.append(fr['data'])
            starts.append(fr['start_ns'])
            rows.append(fr['data'].shape[0])
            markers.extend((t, code, len(blocks) - 1) for t, code in fr['markers'])
    if skipped:
        warn(f'{skipped} frame(s) without EEG samples skipped')
    if not blocks:
        warn('no EEG frames: nothing exported')
        return report
    offsets = np.concatenate([[0], np.cumsum(rows)[:-1]])
    total = int(sum(rows))
    n_ch = blocks[0].shape[1]

    if rate <= 0:  # no session.json: estimate from the amplifier timestamps
        if len(blocks) < 2 or not starts[0] or not starts[-1] or starts[-1] <= starts[0]:
            warn('sampling rate not in session.json and not derivable from timestamps: nothing exported')
            return report
        rate = (total - rows[-1]) / ((starts[-1] - starts[0]) / 1e9)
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
            gaps.append({'frame': k, 'sample': int(offsets[k]), 'ms': round(diff / 1e6, 3),
                         'missingSamples': int(round(diff / period_ns))})

    # 3. Markers, positions as the desktop writes them (see the top of this file).
    def segment(k):
        return 'New Segment', '', int(offsets[k]) + 1, segment_date(starts[k]) if starts[k] else None

    found = [segment(g['frame']) for g in gaps]
    for t, code, k in markers:
        s = int(offsets[k]) if t is None or starts[k] is None else int(offsets[k] + round((t - starts[k]) / period_ns))
        if not 0 <= s < total:
            warn(f'trigger {code} lies outside the data (sample {s} of {total}); not in the .vmrk')
            continue
        found.append(('Stimulus', f's{code}', s, None))
    if files['start']:
        found.append(('Marker', 'Impedance', 0, None))
    if files['end']:
        found.append(('Marker', 'Impedance', max(total - 3, 0), None))  # where the desktop puts it at the end of a file
    vmrk = [segment(0)] + sorted(found, key=lambda m: m[2])

    # 4. Write with pybv (volts -> µV, float32, like the desktop's export) and read the files back to check.
    data = np.concatenate(blocks).T  # (channels, samples), volts
    del blocks
    base = f'{session_id}_R{n:02d}'
    pybv.write_brainvision(data=data, sfreq=rate, ch_names=names, fname_base=base, folder_out=str(out_dir),
                           overwrite=True, resolution=1.0, unit='µV', fmt='binary_float32')
    vhdr = out_dir / f'{base}.vhdr'
    # Channel lines as in the desktop's header, "Ch1=Fp1,,1": no unit, which means µV in BrainVision.
    vhdr.write_text(re.sub(r'(?m)^(Ch\d+=[^,\n]*,,1),µV$', r'\1', vhdr.read_text(encoding='utf-8')), encoding='utf-8')
    write_vmrk(vhdr.with_suffix('.vmrk'), f'{base}.eeg', vmrk)  # replaces pybv's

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
    tol = max(1e-6, float(np.max(np.abs(data))) * 1.2e-7)  # float32 rounding of µV values
    if not (ok_shape and max_err <= tol):
        warn(f'READ-BACK CHECK FAILED: shape ok={ok_shape}, max error {max_err:.3g} V')

    report.update({'file': vhdr.name, 'samplingRate': rate, 'channels': n_ch, 'samples': total,
                   'durationSeconds': round(total / rate, 3), 'gaps': gaps, 'triggers': sum(m[0] == 'Stimulus' for m in vmrk)})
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

    names = load_channel_names()
    folder = args.session.resolve()
    # The session ID comes from the files, not the folder name (the folder may have been renamed).
    found = sorted(folder.glob('*_session.json'))
    session_id = found[0].name[:-len('_session.json')] if found else folder.name
    out_dir = (args.out or folder / 'brainvision').resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    sj = folder / f'{session_id}_session.json'
    try:
        session = json.loads(sj.read_text(encoding='utf-8')) if sj.exists() else {}
    except ValueError:  # damaged, e.g. the phone died while writing it: the EEG files don't depend on it
        session = {}
    if not session:
        print(f'WARNING: no readable session.json in {folder}: rate and marker info will be missing')
    by_n = {r.get('n'): r for r in session.get('recordings', [])}
    recs = find_recordings(folder)
    if not recs:
        sys.exit(f'no recordings (*_R<N>_eeg_<NNN>.pb) found in {folder}')

    reports = []
    for n, files in recs.items():
        print(f'R{n:02d}: {len(files["eeg"])} EEG file(s) ...', flush=True)
        r = export_recording(n, files, by_n.get(n, {}), session_id, out_dir, names)
        reports.append(r)
        if 'samples' in r:
            print(f"     {r['samples']} samples = {r['durationSeconds']} s at {r['samplingRate']:g} Hz, "
                  f"{r['channels']} channels, gaps {len(r['gaps'])}, triggers {r['triggers']} -> {r['file']}")
            for g in r['gaps']:
                print(f"     gap at sample {g['sample']}: {g['missingSamples']} samples ({g['ms']} ms) missing")
            info = by_n.get(n, {})
            for when in ('start', 'end'):
                m = info.get(f'{when}Marker')
                if m and m.get('kind') != 'marker':
                    print(f"     {when} impedance: {m['impedanceMs'] / 1000:.3f} s ({m.get('kind')})")
            if not files['end']:
                print(f"     no end impedance check: {info.get('endReason', 'reason unknown (app stopped?)')}")
        for w in r['warnings']:
            print(f'     WARNING: {w}')

    imp_csv = out_dir / f'{session_id}_impedance.csv'
    if write_impedance_csv(recs, imp_csv, names):
        print(f'impedances -> {imp_csv.name}')
    print(f'done: {out_dir}')
    return 1 if any(r['warnings'] for r in reports) else 0


if __name__ == '__main__':
    sys.exit(main())
