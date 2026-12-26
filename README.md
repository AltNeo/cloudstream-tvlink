# CloudStream + TV Link

This is an unofficial fork of [CloudStream](https://github.com/recloudstream/cloudstream) that connects the app on your phone to the app on your TV. Everything else works as it does in CloudStream.

## What TV Link adds

- **Play on TV:** find something on your phone and send it to the TV. The TV gets the link your phone found, so it doesn't need the same extension.
- **Controls on your phone:** play, pause, seek, volume, source, subtitles, audio track and quality, in the app and on the lock screen. The volume keys change the TV's volume.
- **Next episode:** a 10-second countdown on the TV, which you can cancel from either device. It works while the phone is locked.
- **Phone as remote:** arrows, OK, Back, Home and typing into the TV's search box.
- **Synced Continue Watching:** stop on one device and carry on from the same place on the other. The latest viewing wins. You can turn it off for each paired device.

The two devices talk directly over your home network, and the connection is encrypted. There is no account and no server.

## Set it up

1. [Download the app](https://github.com/AltNeo/cloudstream-tvlink/releases/latest/download/CloudStream-TVLink.apk) and install it on both the phone and the TV. They need to be on the same network.
2. On the TV, open **Settings > TV Link** and choose **Show QR code**.
3. On the phone, open **Settings > TV Link**, choose **Scan QR code** and scan the TV.
4. Play something on the phone and choose **Play on** your TV. The first time, approve the profile.

## Build

**On GitHub:** fork this repo and turn on Actions in your fork, then go to **Actions > Build TV Link app > Run workflow**. The app appears on your fork's Releases page.

**On your computer:** you need JDK 17 and the Android SDK.

```
./gradlew assemblePrereleaseDebug
```

The APK is written to `app/build/outputs/apk/prerelease/debug/`.

## Good to know

- The remote and typing only work inside CloudStream, not in other TV apps.
- CloudStream has to be open on the TV for the phone to connect.
- Profiles with a PIN lock don't sync, and switching profiles on the phone needs a new approval.
- Removing a title on one device doesn't remove it from the other.
- DRM streams and torrents can't be sent to the TV.
- It has been tested on one phone and one TV so far. Headset buttons haven't been tested.

The design is described in [ARCHITECTURE.md](design/lanlink/ARCHITECTURE.md), and open items are in [BACKLOG.md](design/lanlink/tasks/BACKLOG.md).

Please don't report TV Link problems to the CloudStream team. They don't maintain this fork.

---

The original CloudStream README follows. Its download link is for the official app, which doesn't include TV Link.

# CloudStream

**⚠️ Warning: By default, this app doesn't provide any video sources; you have to install extensions to add functionality to the app.**
<p align="left"><a href="https://github.com/recloudstream/cloudstream/releases/download/pre-release/app-prerelease-release.apk"><img src=".github/images/download-cloudstream-pre.png" alt="Download Cloudstream Pre-Release" width=430/></a></p>

[![Discord](https://invidget.switchblade.xyz/5Hus6fM)](https://discord.gg/5Hus6fM)


## Table of Contents: 
+ [About Us:](#about_us)
+ [Installation Steps:](#install_rules)
+ [Contributing:](#contributing)
+ [Issues:](#issues)
  + [Bugs Reports:](#bug_report)
  + [Enhancement:](#enhancment)
+ [Extension Development:](#extensions)
+ [Language Support:](#languages)
+ [Further Sources](#contact_and_sources)


<a id="about_us"></a>

## About us: 

**CloudStream is a media center that prioritizes and emphasizes complete freedom and flexibility for users and developers.** 

CloudStream is an extension-based multimedia player with tracking support. There are extensions to view videos from: 

+ [Librevox (audio-books)](https://librivox.org/) 
+ [Youtube](https://www.youtube.com/)
+ [Twitch](https://www.twitch.tv/)
+ [iptv-org (A collection of publicly available IPTV (Internet Protocol television) channels from all over the world.)](https://github.com/iptv-org/iptv) 
+ [nginx](https://nginx.org/)
+ And more... 


**Please don't create illegal extensions or use any that host any copyrighted media.** For more details about our stance on the DMCA and EUCD, you can read about it on our organization: [reCloudStream](https://github.com/recloudstream)

#### Important Copyright Note: 

Our documentation is unmaintained and open to contributions; therefore, apps and sources, extensions in recommended sources, and recommended apps are not officially moderated or endorsed by CloudStream; if you or another copyright owner identify an extension that breaches your copyright, please let us know. 


#### Features:
+ **AdFree**, No ads whatsoever
+ No tracking/analytics
+ Bookmarks
+ Phone and TV support
+ Chromecast
+ Extension system for personal customization


<a id="install_rules"></a>

## Installation: 

Our documentation provides the steps to install and configure CloudStream for your streaming needs.

[Getting Started With CloudStream:](https://recloudstream.github.io/csdocs/)

<a id="contributing"></a>

## Contributing:
We **happily** accept any contributions to our project. To find out where you can start contributing towards the project, please look [at our issues tab](/cloudstream/issues)



<a id="issues"></a> 
 
### Issues: 
While we **actively** accept issues and pull requests, we do require you fill out an [template](https://github.com/recloudstream/cloudstream/issues/new/choose) for issues. These include the following:

<a id="bug_report"></a>

- [Bug Report Template: ](https://github.com/recloudstream/cloudstream/issues/new?assignees=&labels=bug&projects=&template=application-bug.yml)
  - For bug reports, we want as much info as possible, including your downloaded version of CloudeStream, device and updated version (if possible, current API),
    expected behavior of the program, and the actual behavior that the program did, most importantly we require clear, reproducible steps of the bug. If your bug can't be       reproduced, it is unlikely we'll work on your issue.
    
<a id="enhancment"></a>
  
- [Feature Request Template: ](https://github.com/recloudstream/cloudstream/issues/new?assignees=&labels=enhancement&projects=&template=feature-request.yml)
  - Before adding a feature request, please check to see if a feature request already has been requested.  


### Extensions:
 
**Further details on creating extensions for CloudStream are found in our documentation.**

[Guide: For Extension Developers](https://recloudstream.github.io/csdocs/devs/gettingstarted/) 

<a id="contact_and_sources"></a>

## Further Sources: 

As well as providing clear install steps, our [website](https://dweb.link/ipns/cloudstream.on.fleek.co/) includes a wide variety of other tools, such as: 
- [Troubleshooting](https://recloudstream.github.io/csdocs/troubleshooting/)
- [Further CloudStream Repositories](https://recloudstream.github.io/csdocs/repositories/) 
- Set-Up for other devices, such as:
  - [Android TV](https://recloudstream.github.io/csdocs/other-devices/tv/)
  - [Windows](https://recloudstream.github.io/csdocs/other-devices/windows/)
  - [Linux](https://recloudstream.github.io/csdocs/other-devices/linux/)
- And more...

<a id="languages"> </a>  

### Supported languages:

Even if you can't contribute to the code or documentation, we always look for those who can contribute to translation and language support. Your contribution is exceptionally appreciated; you can check our translation from the figure below. 

<a href="https://hosted.weblate.org/engage/cloudstream/">
  <img src="https://hosted.weblate.org/widgets/cloudstream/-/app/multi-auto.svg" alt="Translation status" />
</a>
