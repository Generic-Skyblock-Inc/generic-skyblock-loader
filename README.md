# Generic Skyblock Loader

preboot auto update and hot reload loader for [generic-skyblock-mod](https://github.com/Generic-Skyblock-Inc/generic-skyblock-mod)

one jar works for every supported minecraft version, it checks the latest release before minecraft initializes and checks for updates in-game so you can reload gsm with `/hotreload apply gsm` without restarting

## how to use

1. install fabric loader, fabric api and fabric language kotlin for your minecraft version (see [generic-skyblock-mod](https://github.com/Generic-Skyblock-Inc/generic-skyblock-mod#how-to-install))
2. put `gsm-loader.jar` in your `.minecraft/mods` folder
3. remove any manual `gsm-*.jar` from `mods` (if one is left in `mods`, the loader skips auto loading)

the loader cant update itself, when a new loader is out you get a chat message with the download link, swap the jar in `mods` and restart

downloaded jars are verified against `SHA256SUMS.txt` and cached in `.minecraft/gsm/loader`, offline launches fall back to the cached jar

## commands

* `/hotreload check` check for a new gsm or loader release now
* `/hotreload status` show versions, skipped mixins and the other mods on those classes, send this with bug reports
* `/hotreload apply gsm` swap to a downloaded update in-game without restarting

## jvm flags

* `-Dgsm.loader.offline=true` skip network check and boot the cached jar
* `-Dgsm.loader.skip=true` skip loading gsm
* `-Dhotreload.disable=true` disable the hot reload framework and load normally
* `-Dhotreload.updates=false` disable in-game update checks
* `-Dhotreload.debug=true` log more and save every changed class to `.minecraft/.hotreload/changes`

## building from source

```
./gradlew check
```

the jar ends up in `build/libs`

## repos

* [generic-skyblock-mod](https://github.com/Generic-Skyblock-Inc/generic-skyblock-mod) - minecraft fabric mod for 26.2 and 26.3
* [generic-skyblock-loader](https://github.com/Generic-Skyblock-Inc/generic-skyblock-loader) - preboot auto update loader jar
* [generic-skyblock-web](https://github.com/Generic-Skyblock-Inc/generic-skyblock-web) - website and api ([genericskyblockmod.com](https://genericskyblockmod.com))
* [generic-skyblock-bot](https://github.com/Generic-Skyblock-Inc/generic-skyblock-bot) - discord skyblock stats bot

## license

this project is licensed under the **[mit license](LICENSE)**
