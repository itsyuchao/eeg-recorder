# EEG Recorder

An Android app that keeps a complete copy of every EEG recording on the phone when you record with an ANT Neuro
eego™ amplifier through the **eego remote** app.

## Why

To prevent data loss when Wi-Fi drops.

With **eego remote**, the amplifier plugs into a phone and the desktop software receives the data over Wi-Fi. When the
Wi-Fi drops for more than a few seconds, the desktop loses samples.

## How it works

EEG Recorder runs on the same phone, between **eego remote** and the desktop.

```
amplifier ─USB─→ eego remote ─→ EEG Recorder ─┬─→ phone storage (complete copy)
                                              └─→ Wi-Fi ─→ desktop (live view and control)
```

- It saves every recording on the phone.
- It passes all desktop commands and data through unchanged while the Wi-Fi is stable.
- If the desktop disconnects, it keeps the amplifier and the phone copy continues without a break.
- Samples keep the amplifier's time stamps and triggers are saved, so both copies line up.

**Trade-off:** the desktop does not reconnect and resume by itself. After a Wi-Fi drop, stop on the phone and on the
desktop, reconnect, and start a new recording.

## Requirements

- An Android 11+ phone with **eego remote** installed and working with your amplifier (from ANT Neuro, not included).
- The phone and the desktop on the same Wi-Fi.

## Install

1. Download `eeg-recorder-<version>.apk` from [Releases](../../releases) on the phone and open it.
2. Allow installing unknown apps. If Play Protect warns, choose **Install anyway**.
3. In EEG Recorder, tap **Battery** and set both EEG Recorder and **eego remote** to *Unrestricted*.

## Use

1. Plug in the amplifier and open **eego remote**.
2. Open EEG Recorder, enter a subject ID (optional) and tap **Start**.
3. On the desktop, connect to the amplifier whose name ends in **`-PICKME`**.
4. Record on the desktop as usual.
5. Stop on the desktop, or tap **Stop** on the phone (it first saves a 3 s impedance check).

The phone saves recordings only, not previews. It finds them from the ~3 s impedance check the desktop runs at the start
and end of each recording.

An amber message ("Desktop lost", "Amplifier unplugged") means: stop on both, reconnect, start again.

## Files

Each session is saved in `Documents/eeg-recorder/<subject ID>_<date>-<time>/`. Per recording (R01, R02, …) there are the
start and end impedance checks and the EEG in 5-minute files, plus `session.json` and `events.log`.

To convert to BrainVision (`.vhdr`, `.vmrk`, `.eeg`), with triggers and any gaps marked, copy the folder to a computer:

```sh
pip install -r tools/requirements.txt
python tools/eeg_export.py <session folder>
```

## Troubleshooting

- **The desktop lists no `-PICKME` amplifier.** Check that EEG Recorder shows *Relaying*. If the desktop lists no
  amplifier at all, not even **eego remote**'s own, the problem is between the desktop and the phone: check that both
  are on the same Wi-Fi, and restart the desktop software.

## Build

```sh
cd app && ./gradlew assembleDebug
```

## License and disclaimer

The code is released under the [MIT License](LICENSE).

This project is not affiliated with, endorsed by, or supported by ANT Neuro or eemagine Medical Imaging Solutions GmbH.
eego™ is a trademark of its respective owner and is used here only to identify compatible hardware and software. The
**eego remote** app, the eego SDK and their documentation have their own terms and are not included. EEG Recorder is
research software, not a medical device, and is provided as is: validate it for your own use.

## Credits

Developed at Suthana Lab, Duke University for EEG research use.
