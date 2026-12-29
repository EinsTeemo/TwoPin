# TwoPin

Two phones, one iPhone and one Android, send each other their location every 5, 10, 15 or 20 minutes. Each phone chooses its own interval. The iPhone also has an optional Battery saver. The two phones can also chat with each other and send photos and GIFs.

> **Disclaimer:** This tool has been fully written by AI. It has not had an independent code or security review. Use it at your own risk.

- `server/`: small relay for your Linux server (Python, no extra packages)
- `android/`: Android app (Kotlin). Open this folder in Android Studio.
- `ios/`: iPhone app (Swift). Open `TwoPin.xcodeproj` in Xcode.

The finished Android app (`TwoPin-android.apk`) and the source are on the [Releases page](https://github.com/EinsTeemo/TwoPin/releases/latest). There is no ready-made iPhone app, because Apple requires you to sign it with your own account in Xcode.

Positions, messages, photos and profile photos are encrypted on the phone (AES-256-GCM), and every message and photo has its own key. The server holds only the newest encrypted position of each phone, in memory, for at most 24 hours. Messages and photos stay in memory only until the other phone has stored them. The server never gets the key. The maps come from Apple and openfreemap.org, so those services see which map area is opened. If you switch on message alerts for the iPhone, ntfy.sh learns that a message is waiting, but not what it says. If you set up the GIF search, KLIPY sees what you search for and which GIFs the two phones load.

## 1. Linux server

You need a (sub)domain that points to the server, for example `loc.example.com`. The apps refuse unencrypted connections.

1. On the Mac, open Terminal in the folder that contains `TwoPin` and copy the folder to the server. Replace `USER` and `SERVER`:

       scp -r TwoPin/server USER@SERVER:twopin

2. Log in and install:

       ssh USER@SERVER
       cd twopin
       sudo sh install.sh

3. Copy the access token it prints. To see it again: `sudo cat /etc/twopin/token`
4. Check whether a web server already uses the HTTPS port:

       sudo ss -tlnp | grep ':443'

5. Add HTTPS.

   **Nothing was listed:** install Caddy, which gets the certificate by itself. Ports 80 and 443 must be open in the firewall.

       sudo apt install caddy
       sudo nano /etc/caddy/Caddyfile

   Replace the content with this, using your domain, then run `sudo systemctl reload caddy`:

       loc.example.com {
           reverse_proxy 127.0.0.1:8787
       }

   **nginx was listed:** install certbot if needed (`sudo apt install certbot`), then run this with your domain. The optional second address is a site already on this server; if it stops answering as before, the change is undone.

       sudo sh setup-nginx.sh loc.example.com other-site.example.com

6. Open `https://loc.example.com/health` in a browser. It must show `{"ok": true}`.

## 2. iPhone

1. Open `ios/TwoPin.xcodeproj` in Xcode 27.1 or later. The app itself runs on iOS 17 or later.
2. Xcode menu > Settings > Accounts > add your Apple Account.
3. Connect the iPhone by cable, unlock it and tap Trust.
4. In Xcode, click TwoPin at the top of the left column, then the TwoPin target > Signing & Capabilities. Choose your team, then do the same for the TwoPinWidget target. If Xcode says the bundle identifier is taken, change `app.twopin.duo` to something of your own in both targets. The widget's must be the app's plus `.widget`.
5. Choose the iPhone in the device list at the top and press the Run button.
6. The iPhone may ask for Developer Mode: Settings > Privacy & Security > Developer Mode, then restart. If it reports an untrusted developer: Settings > General > VPN & Device Management > trust your account.

With a free Apple Account the app stops opening after 7 days, and you have to press Run again. A paid Apple Developer membership extends this to a year.

## 3. Android

1. On the phone, download `TwoPin-android.apk` from the [Releases page](https://github.com/EinsTeemo/TwoPin/releases/latest), open it, and allow installing from this source.
2. After pairing, tap "Fix" next to the red line about battery optimisation. After switching sharing on, do the same for location and choose "Allow all the time".
3. Some makers (Samsung, Xiaomi, OnePlus, Huawei) have their own battery manager. If updates or messages stop, set TwoPin to "Unrestricted" or "Never sleeping" there.

## 4. Pair the phones

1. On either phone choose **First phone**, then enter a name, `https://loc.example.com` and the access token.
2. Tap **Pairing > Copy code** and send it to the other phone through a private messenger. Delete the message afterwards: whoever has the code can see both locations and take part in the chat.
3. On the other phone choose **I have a code** and paste it.
4. Switch on **Share my location** on both phones. On the iPhone, allow "While Using", then "Always", and keep Precise Location on.

Tap the other person's name to center the map on them.

On the inner display of an iPhone Duo (iOS 27.1 or later), the settings are on the left and the map fills the right, up to the edge behind the status bar. Both stay clear of the fold.

## 5. Widget

The widget shows the other phone on a small map, with the name and the time of the position. The time turns red when updates are overdue. The round arrow refreshes it, and a tap anywhere else opens the app.

- **iPhone:** hold an empty spot on the home screen, then Edit > Add Widget, and search for TwoPin. There are three sizes. iOS decides when widgets refresh, usually every 15 to 60 minutes.
- **Android:** hold an empty spot on the home screen, then Widgets > TwoPin. It refreshes each time this phone sends its own position, or about every 30 minutes while sharing is off.

The iPhone hides the widget's content while it is locked.

## 6. Update now and Battery saver

**Update now** (both apps) sends this phone's position right away if it is sharing, and gets the newest position of the other phone. It cannot make the other phone take a new position.

**Battery saver** (iPhone only, off by default) replaces the fixed interval. The iPhone closes its permanent location session and sends a position:

- when you open TwoPin,
- after it has moved about 500 m, at most about every five minutes,
- when a TwoPin widget refreshes, if iOS gives the widget the location. It does so only for a short time after the widget was visible.

Before you switch it on:

- Install version 1.2 or later on both phones. Older versions show "every 0 min" and a wrong overdue warning.
- On the iPhone, set Settings > Privacy & Security > Location Services > TwoPin to "Always" and keep Settings > General > Background App Refresh on.
- Short moves can be missed. The other phone shows "updates on movement" and gives no overdue warning, so check the time of the position.
- The server forgets a position after 24 hours. If the iPhone sent nothing for a day, the other phone shows "Not sharing right now".

## 7. Messages

**Messages** opens the chat. It works whether location sharing is on or off. Both phones and the server need version 1.3. To update a server, copy the `server` folder to it again, then run in it:

- with nginx: `sudo sh setup-nginx.sh loc.example.com other-site.example.com`, as in part 1. This also updates TwoPin's own nginx file, because nginx otherwise rejects photos.
- with Caddy: `sudo sh install.sh`

The access token stays the same.

After the update, open TwoPin once on both phones. They then agree on their keys by themselves; you do not have to pair again. Until that has happened, messages show "Waiting to send".

What happens to a message:

1. It is encrypted on your phone and waits in the server's memory. It is never written to the server's disk.
2. The other phone stores it, sends back an encrypted confirmation and deletes it from the server. Your phone then shows "Delivered".
3. If the other phone cannot be reached, the server deletes the message after 7 days. If that happens or the server restarts, your phone uploads it again the next time it connects.

### Photos, GIFs and pins

- **Photos:** tap +, choose up to five and send them. They appear in the chat; a tap enlarges one, and the arrow at the top right saves it to your photos. TwoPin shrinks photos to at most 2048 pixels and removes the location and camera details. GIFs from your own photos are sent unchanged, up to 8 MB.
- **Profile photo:** choose it under **My profile photo** on the main screen. The other phone gets it like a message.
- **Pins:** hold a message and choose **Pin**. The pin at the top right lists all pinned messages, and a tap jumps to one. A small pin beside a message marks it as pinned. Both phones share the same pins.
- **Jump down:** when you read older messages, an arrow at the bottom right takes you back. It is coloured when something new has arrived.

A photo is deleted from the server's memory as soon as the other phone has stored it, at the latest after 7 days.

**GIF search** uses [KLIPY](https://klipy.com) and needs a free key of your own:

1. Create an account at [partner.klipy.com](https://partner.klipy.com), then API Keys > Add Platform, and create a key. A test key allows 100 requests per hour.
2. In the chat, tap **GIF** and paste the key. The other phone gets it by itself.

GIFs from the search are not stored. Both phones load them from KLIPY each time, so KLIPY sees the phones' internet addresses. Without a key, no GIF search is made.

### Android

TwoPin keeps one connection to the server open, so messages normally arrive within seconds, also while the app is closed. Android requires a permanent notification for this, "Ready for messages". You can hide it: hold the notification and switch off "Connection for messages". The battery exemption (see part 3) is needed, otherwise Android cuts the connection while the phone sleeps.

### iPhone

While TwoPin is open, messages arrive within seconds. Closed apps can only be woken by Apple's push service, which needs a paid Apple Developer membership. The free app [ntfy](https://apps.apple.com/app/ntfy/id1625396347) fills this gap: it shows "New message", and a tap on it opens the chat in TwoPin.

1. In TwoPin, tap **Message alerts** and get ntfy from the App Store.
2. Tap **Copy your topic**. In ntfy, tap +, paste the topic and subscribe. Allow notifications.
3. Back in TwoPin, switch on **Alerts through ntfy** and tap **Send a test**.

The alert goes from your server to ntfy.sh and only if the iPhone has not fetched the message within about three seconds. The message itself is loaded when you open TwoPin, so the sender sees "Delivered" only then. Without ntfy, the iPhone looks for messages when it sends a position or when iOS allows it, which can take hours.

After unpairing, the topic changes. Set up the alerts again then.

### How it is protected

- The keys follow Signal's [Double Ratchet](https://signal.org/docs/specifications/doubleratchet/). Every message gets a new key that is deleted after use, and both phones keep mixing in fresh random keys. Someone who gets hold of the pairing code later cannot read recorded older messages with it. This is an own implementation of that design with the encryption functions of iOS and Android, not Signal's code.
- Every message is padded to one of four sizes, so the server sees only a rough size class. For photos it sees the approximate size.
- The server can see when messages are sent, but not what they say.
- ntfy.sh sees your server's address, the time and a random-looking topic name, never the text or a name.
- The pairing code proves who is who. Someone who has it and also controls the server or the connection could pretend to be the other phone. If it may have leaked, unpair both phones and pair them with a new code.
- The history is only on the two phones and not in backups. It is protected by the phone's own encryption, so anyone who can unlock a phone can read it. Unpairing, or deleting the app, deletes it.

## Good to know

- Do not swipe the iPhone app away in the app switcher. That ends it, and updates may stay away until you open it again.
- After an iPhone restart, sharing resumes once the phone has been unlocked and has moved a fair distance, or when you open the app.
- Without Battery saver, the iPhone keeps a location session open between updates, because iOS has no exact timer for apps. The location indicator stays visible and it uses extra battery.
- Without a connection, a position is skipped and the next one is sent as usual. The other phone marks updates as overdue after about two missed intervals.
- To rebuild the APK: in `android/`, run `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleRelease`. Android only installs an update that was signed on the same computer as the version already on the phone. Otherwise, uninstall the old version first and pair again.

## License

TwoPin is under the [MIT License](LICENSE). The Android app contains third-party components with their own licenses, listed in [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt).
