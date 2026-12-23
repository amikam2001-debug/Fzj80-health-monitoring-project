# OBD Monitor prototype (background service)

Build the APK (pick one):
A) GitHub, no Android Studio: create a repo, upload this folder's contents, open the Actions tab, run "build", then download the "obd-monitor-apk" artifact.
B) Android Studio: File > Open this folder, wait for sync, Build > Build APK(s). Output: app/build/outputs/apk/debug/app-debug.apk

Install: copy the APK to a USB stick, open it on the head unit, allow "install unknown apps".

First run: 1. Choose adapter (key on, adapter plugged in). 2. Start monitoring. Tap Allow background running and Floating status.

CarPlay test: leave it running 30 minutes with CarPlay on screen. Check: link drops, longest gap, unexpected restarts, failed requests. Logs: Android/data/com.example.obdmonitor/files/logs (JSON lines; "hb" lines every 10 s show if the app froze).
