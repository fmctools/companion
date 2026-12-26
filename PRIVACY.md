# FMC Companion privacy policy

Last updated: December 26, 2026

FMC Companion (iOS and Android) installs watch faces, firmware and apps on the CMF Watch Pro 2 and passes data
between the phone and the apps on the watch. It has no ads and no tracking, and it doesn't sell or share your data.
It counts anonymous usage events (see below).

## What stays on your phone and watch

- **Bluetooth.** The app talks to your watch over Bluetooth. The watch's keys and the list of faces on it are kept
  on the phone.
- **Permissions you grant to watch apps.** Your answers are stored only on the phone. Deleting an app from the watch
  with FMC Companion forgets them.
- **Notifications from watch apps.** A watch app you allow can show a notification on the phone with its own text.
  It's posted locally and not sent anywhere.
- **Background refresh for watch apps.** A watch app can ask the phone to repeat one of its requests on a schedule
  (a web request to a host you allowed, the weather, your calendar) so its widget is fresh. The list is on the app's
  page with a switch each; Reset permissions or deleting the app removes them. The web requests leave the phone as
  described below.
- **Data watch apps keep on the phone.** A watch app can store up to 64 KiB of its own data on the phone. It stays
  in the app's files on the phone, isn't backed up, and goes when you delete the app from the watch with FMC
  Companion.
- **Headers and cookies for watch apps' web requests.** Headers you type for an app and a host (an API key, for
  example) are kept encrypted on the phone (iOS Keychain, Android Keystore) and never sent to the watch. Cookies a
  host sets are kept in memory per app and host. Reset permissions or deleting the app forgets both.
- **Calendar.** When you allow a watch app to use your calendars, upcoming events are read on the phone and sent to
  the watch over Bluetooth. They are not sent anywhere else.
- **Reminders (iPhone).** When you allow a watch app to use your reminders, the incomplete ones are read on the
  phone and sent to the watch, titles only if you turn on "Show text on the watch". The app can mark one done.
- **What plays (Android).** When you allow a watch app to use media, the title, artist and player of what plays on
  the phone go to the watch, and the watch can play, pause and skip.
- **Notifications (Android).** When you allow a watch app to use notifications, their text is sent only to the watch.
- **Voice transcription (on-device default).** By default, FMC Companion transcribes watch-recorded speech using your phone's built-in speech recognizer (Android `SpeechRecognizer` / Apple `SFSpeechRecognizer`). Recorded audio is processed in memory (or a short-lived temporary file on iOS deleted immediately after recognition), is not retained by Companion, and is never logged. The resulting transcript is sent to the watch over Bluetooth.
- **Documents folder.** When you allow a watch app to use a documents folder and choose a folder on your phone, that app can list, read, create, edit, and delete existing and new supported text files (`.md`, `.markdown`, `.txt`) in that folder. Files and transcripts saved there remain in your folder until you or the app deletes them.

## What leaves the phone

- **fmc.tools.** The catalog of watch faces, apps and firmware comes from fmc.tools. If you sign in, your fmc.tools
  account (email, name, avatar) and your likes are handled by fmc.tools under its own terms.
- **Weather and town.** When you allow a watch app to use location or weather, the phone's location is used to get
  the weather and the town's name. On iOS this goes through Apple's WeatherKit and geocoder; on Android, through
  Open-Meteo (location rounded to about 1 km) and the system's geocoder. The watch gets only the town and the
  weather, with the location rounded to about 10 km.
- **Web requests by watch apps.** A watch app can read from and send data to an `https://` address only on a host
  you allowed for it (GET, POST, PUT, PATCH, DELETE). The request carries what the watch app put in it, the headers
  you set for that app and host, and the cookies that host set earlier. The host's answer goes to the watch.
- **Updates (Android).** The app checks GitHub for a newer release.
- **Optional third-party voice transcription (Groq).** If you grant `groq`, enter your own Groq API key, and configure Groq as fallback or primary transcriber, recorded speech is sent as a WAV file to `https://api.groq.com/openai/v1/audio/transcriptions` (`whisper-large-v3-turbo`) for transcription. Your Groq API key is stored encrypted on the phone (iOS Keychain, Android Keystore) and is sent only to `api.groq.com`—never to the watch or logs. Audio is not retained by Companion after the request finishes.

## Anonymous usage statistics

The app sends anonymous usage events to Aptabase, which we host ourselves, so we can see which features get used.
The events are: the app started, a watch was connected (with stock or patched firmware), a watch face was installed
(its fmc.tools id), a watch app was installed or deleted (its name), and the App Loader or the firmware was updated.
An event carries the app version, the operating system, the language and the country worked out from the IP
address. The IP address itself isn't stored, and there is no device id, account or cookie, so events can't be tied
to you. They never carry your location, calendar, notifications or anything you type.

Bluetooth traffic to the watch is not encrypted end to end: anyone nearby with a Bluetooth scanner could read what
goes to the watch.

## Contact

Questions: open an issue at https://github.com/fmctools/companion/issues.
