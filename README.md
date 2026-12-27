# EEG Recorder

An Android app that keeps a copy of each recording on the phone when you record with an ANT Neuro eego™ amplifier
through the **eego remote** app.

## Why

To reduce data loss when Wi-Fi drops.

With **eego remote**, the amplifier plugs into a phone and the desktop software receives the data over Wi-Fi. When the
Wi-Fi drops for more than a few seconds, the desktop can lose samples.

## How it works

EEG Recorder runs on the same phone, between **eego remote** and the desktop.

```
amplifier ─USB─→ eego remote ─→ EEG Recorder ─┬─→ phone storage (local copy)
                                              └─→ Wi-Fi ─→ desktop (live view and control)
```

- It keeps a copy of each recording on the phone.
- It relays commands from the desktop and data to the desktop.
- If the desktop disconnects, it is designed to keep the amplifier recording, and the phone copy continues.
- It saves the amplifier's time stamps and triggers, so the copies can be aligned.

**Trade-off:** the desktop does not resume by itself. After a Wi-Fi drop, stop on the phone and on the desktop,
reconnect, and start a new recording.

## Tested setup

- Amplifier: EE-225, 70 channels, 500 and 1000 Hz
- Phone: Samsung Galaxy S25 FE, Android 16 and 17
- **eego remote** 2.0.2.1355

Other setups are untested.

## Requirements

- An Android 11+ phone with **eego remote** installed and working with your amplifier (not included).
- The phone and the desktop on the same Wi-Fi.

## Install

1. Download `eeg-recorder-<version>.apk` from [Releases](../../releases) on the phone and open it.
2. Allow installing unknown apps. If Play Protect warns, choose **Install anyway**.
3. In EEG Recorder, tap **Battery** and set both EEG Recorder and **eego remote** to *Unrestricted*.

## Use

1. Plug in the amplifier and open **eego remote**.
2. Open EEG Recorder, enter a subject ID (optional) and tap **Start**.
3. On the desktop, connect to the amplifier whose name ends in **`-PICKME`**.
4. Record on the desktop as usual. Check that the phone shows *Recording*.
5. Stop on the desktop, or tap **Stop** on the phone (it first saves a 3 s impedance check).

The phone detects a recording from the ~3 s impedance check the desktop runs at its start and end. Previews are not
saved. If the phone does not show *Recording*, it is not saving.

An amber message ("Desktop lost", "Amplifier unplugged") means: stop on both, reconnect, start again.

## Files

Sessions are saved in `Documents/eeg-recorder/<subject ID>_<date>-<time>/`. Each recording (R01, R02, …) has its start
and end impedance checks and the EEG in 5-minute files. `session.json` and `events.log` describe the session.

To convert to BrainVision, copy the folder to a computer and run:

```sh
pip install -r tools/requirements.txt
python tools/eeg_export.py <session folder>
```

This also writes `<session>_impedance.csv`: the start and end impedance values of every recording, per channel.
Channel names come from `tools/channels.csv` (63 EEG + EOG + 6 bipolar); any recording without exactly these 70 channels
stops with an error.

## Troubleshooting

**No `-PICKME` amplifier on the desktop:** check that EEG Recorder shows *Relaying*. If **eego remote**'s own entry is
missing too, check that both devices are on the same Wi-Fi and restart the desktop software.

## Build

```sh
cd app && ./gradlew assembleDebug
```

## Disclaimer

Research use only. Not a medical device and not for clinical or diagnostic use. Provided as is. Test it with your own
setup and check your recordings before relying on it.

Not affiliated with or endorsed by ANT Neuro. eego is a trademark of its owner.

## License

[MIT](LICENSE). Developed at Suthana Lab, Duke University for EEG research use.
