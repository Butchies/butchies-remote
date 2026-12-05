# Butchies Remote

Handy-App (Android) zum Ansehen und Steuern von Video Converter AI, Encode Studio AI und KI Studio – über den Butchies Hub auf dem NAS.

- `hub/butchies_hub.py` – Hub fürs NAS (nur Python, Port 8099)
- `agent/remote_agent.py` – Meldung der Programme an den Hub (liegt auch in den drei Programmen)
- `pc/` – Windows-Programm: Steuerung + Hub-Zentrale (`ButchiesRemote.exe`, Release `pc-v…`)
- `android/` – App (native Kotlin, ohne WebView) mit GitHub-Workflow, der die APK baut (`Butchies-Remote.apk`)

Anleitung: siehe das Dokument „Butchies Remote – Anleitung“.
