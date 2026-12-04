# Metrolist for CarPlay

A personal fork of [Metrolist](https://github.com/MetrolistGroup/Metrolist), the YouTube Music client, with an iOS build made for CarPlay. All credit for the app goes to the Metrolist contributors; this fork only changes how it plays in the car. It is not affiliated with or supported by the Metrolist project.

## What is different

- **Gapless audio engine for CarPlay and AirPlay.** These routes buffer audio far ahead, and AVPlayer makes them stutter at every song change. When the phone plays to a car or AirPlay device, songs play through one continuous `AVSampleBufferAudioRenderer` stream instead. The next song and any crossfade are mixed into that stream, so the car never sees a song change.
- **Siri.** Say "Play *song, artist, album or playlist* on Metrolist". The app searches YouTube Music and plays the best match; albums and playlists play in order, artists shuffled.
- **Its own bundle ID** (`hehbveh.MetrolistApp.CarPlay`), so it installs next to the official app.

While the engine plays, the equalizer, pitch and speed settings do not apply, and a song starts once its audio has downloaded.

## Install

Each new Metrolist release is merged into the `carplay` branch, built, and published under [Releases](https://github.com/hehbveh/metrolist-carplay/releases) as an IPA (`Metrolist-CarPlay-<version>.ipa`). The IPA is not signed with a certificate; sign and install it with [Sideloadly](https://sideloadly.io) or a similar tool, using an Apple developer account whose App ID has CarPlay Audio, SiriKit, App Groups and Associated Domains enabled. CarPlay audio apps need Apple's CarPlay entitlement, which a free account cannot get.

## Keeping up with Metrolist

`.github/workflows/sync-upstream.yml` runs daily, on demand and on every push to `carplay`:

1. It merges `MetrolistGroup/Metrolist` `main` into `carplay`. On a conflict it stops and the merge has to be done by hand.
2. When Metrolist has published a release that this fork has not built yet, it builds the IPA and publishes it as a release of this fork, tagged `<version>-carplay`. Run the workflow by hand with **Build even without a new release** to build the current `carplay` branch.

Pushing merges that change upstream's workflow files needs a `SYNC_TOKEN` secret holding a token with the `workflow` scope.

## License

Metrolist is licensed under the [GNU General Public License v3.0](https://github.com/hehbveh/metrolist-carplay/blob/carplay/LICENSE), and so is this fork.
