# Beam for Android (phone → projector)

The phone runs its own little Beam server, so the laptop doesn't need to be on.

## One-time: build and install
1. Install **Android Studio** (developer.android.com/studio). Default options are fine.
2. Android Studio → **Open** → pick this `android` folder. Wait for "Gradle sync" to finish (first time downloads a lot).
3. On the Pixel: Settings → About phone → tap **Build number** 7 times. Then Settings → System → Developer options → turn on **USB debugging**.
4. Plug the phone into the laptop, allow the prompt on the phone.
5. Click the green **Run ▶** button. Beam installs and opens on the phone. After that it stays installed like any app.

## Every time
1. Open **Beam** on the phone, tap **Start beaming**, choose **Entire screen**.
2. On the projector, open the address shown in the app (`http://<phone IP>:8080`) and bookmark it.
3. Press OK on the remote once for fullscreen.

Phone and projector must be on the same Wi-Fi. Sound isn't sent yet (video first).
