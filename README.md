# MANS-AI

Android companion prototype for Brawl Stars practice.

## Current prototype
- Android app shell with a clear status dashboard.
- Screen-capture permission flow using Android MediaProjection.
- Experimental frame analysis for high-contrast red/orange regions.
- Optional accessibility service declaration for future calibrated movement experiments.
- GitHub Actions builds a debug APK on every push.

## Important limitations
This is an experimental prototype, not a proven gameplay bot. Color regions are not reliable projectile recognition. Do not enable automatic input during competitive matches. Detection, player localization, trajectory prediction, joystick calibration, and device testing are still required.

## Build
Open the repository's Actions tab and download the `MANS-AI-debug-apk` artifact after the workflow completes.
