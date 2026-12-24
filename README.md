<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/logo-dark.png">
    <img src="docs/readme/logo.png" width="252" alt="Droid">
  </picture>
</p>

<h3 align="center">Put your ChatGPT or Claude plan to work on your phone.</h3>

<p align="center">Droid is an AI that uses your Android apps for you, on a screen of its own, while you keep using your phone.<br>No plan? Start free, with no account.</p>

<p align="center">
  <a href="https://github.com/AlexanderDetkov/droid/releases/latest/download/droid-arm64.apk"><img src="docs/readme/download.png" width="285" alt="Download for Android"></a>
</p>

<p align="center">
  Android 13 or later · Free and open source ·
  <a href="https://getdroid.app/">Website</a> ·
  <a href="docs/how-it-works.md">How it works</a>
</p>

<br>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/demo-dark.webp">
    <img src="docs/readme/demo.webp" width="560" alt="Asked to fill out a dentist's new patient form, Droid works on its own screen while you keep using your phone: it finds the insurance card in Photos and the X-ray in Drive, fills in the form, and asks before it sends">
  </picture>
</p>

<br>

## What it does

- **Uses your apps.** It taps and types the way you do, on a screen of its own, so it works with almost any app.
- **Does the whole job.** It finds what it needs across your apps and acts in them.
- **Answers you can use.** Not a wall of text, but a small app made for the task, with the next step a tap away.
- **Several tasks at once,** while you keep using your phone or put it away.
- **Ask in a second.** Hold the power button and talk.
- **Your choice of AI.** Free models with no account, your ChatGPT account, or a Claude plan.
- **Speaks your language.** English, Spanish, French, German, Portuguese, Italian, Russian, Ukrainian, Polish, Dutch,
  Chinese, Japanese, Korean, Hindi and Indonesian: the screens, Dash and voice input.
- **No Droid servers.** Your logins stay on your phone, and the code is open.

<br>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/screens-dark.png">
    <img src="docs/readme/screens.png" width="800" alt="Just ask: Droid's home screen. It uses your apps: Dash reading the Tahoe group chat on his own screen. Answers you can use: the app he made, Sam owes you $206.62, with Ask Sam to pay">
  </picture>
</p>

## Install

1. **Download [droid-arm64.apk](https://github.com/AlexanderDetkov/droid/releases/latest/download/droid-arm64.apk)
   on your phone** and open it. When Android asks, allow installing apps from your browser, then tap Install.
2. **Open Droid and follow Dash.** Without root, he walks you through turning on Wireless debugging and pairing once.
   When Android asks, tick **Always allow on this network**, so Droid starts by itself after a restart.
3. **Pick an AI.** Setup takes about five minutes.

> [!TIP]
> If you use [Obtainium](https://obtainium.imranr.dev),
> [add Droid to it](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/AlexanderDetkov/droid)
> instead, and it installs each new version for you.

**You need** Android 13 or later and about 350 MB, plus about 600 MB for voice, which downloads on Wi-Fi (170 MB in
Chinese, Japanese and Korean; 890 MB in Hindi and Indonesian). Without root, Developer options and USB debugging stay on.

**To remove it,** tap Settings → Setup and updates → Remove Droid's Linux, then uninstall the app.

<details>
<summary>Check the download</summary>
<br>

Every release is signed with the same key. Its certificate's SHA-256:

```
82:2F:C0:67:BF:29:8D:07:16:DF:D1:54:0F:13:FF:DB:5D:C7:2D:B9:F3:02:F0:24:9D:25:1A:D2:CE:4E:CF:8F
```

</details>

## Privacy and safety

- **Your AI sees what Droid works on.** Your requests, pictures of its screen and whatever it opens go to the AI you
  picked. Droid itself only downloads what setup needs and checks GitHub for updates once a day.
- **It has real power on your phone.** With root it can read every app's data. A web page or a message could try to
  steer it, so give it jobs you'd trust it with.
- **Without root, USB debugging stays on,** and some banking apps refuse to run while it is.
- **Voice match is weaker than your fingerprint:** a recording of your voice can pass it.

## Build

Needs JDK 17 and the Android SDK.

```sh
./gradlew assembleDebug
./gradlew testDebugUnitTest lintDebug
```

On an emulator, the debug build plays a recorded agent, so you can work on the app without an AI account. How Droid works
inside, from its hidden screen to its voice models: [docs/how-it-works.md](docs/how-it-works.md).

Found a problem? [Open an issue](https://github.com/AlexanderDetkov/droid/issues/new/choose) and paste in Setup's
"Copy diagnostics".

## License

Droid is free software under the [GNU GPL 3.0](LICENSE): you can use, change and share it, and if you share a changed
version, you share its source under the same license. It's an independent project, not affiliated with Anthropic or
OpenAI. It installs Claude Code, Codex or OpenCode from their makers, and you sign in with your own account. Everything
else it uses, and their licenses, is listed in the app under Settings → About.
