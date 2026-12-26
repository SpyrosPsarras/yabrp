# Android emulator

One phone and one car, in a Proxmox container with KVM. `emu` starts them, connects adb and drives them.

```text
emu start [--cold]          start from the saved snapshot, or boot from zero
emu connect                 open the SSH forward and run adb connect
emu install <file.apk>      install and grant the permissions
emu shot <file.png>         save a screenshot here
emu gps <lat> <lon>         set one position
emu track <file.gpx> [sec]  play a GPX track, one point every [sec] seconds (default 1)
emu adb <args...>           any adb command, for example: emu adb logcat
emu save                    replace the start snapshot with the current state
emu status                  what runs, and the memory in use
emu stop                    stop it and free the memory
```

All commands use the phone. Set `EMU_AVD=car` for the car. Both can run at the same time.

**A start always goes back to the snapshot.** Apps and settings from the last run are gone. `emu save` changes that
for everybody, so save only a clean state.

## Settings

Put these in `~/.config/yabrp/emulator.env`, or export them. They do not belong in this public repo.

```sh
EMU_SSH=   # SSH name of the Proxmox host
EMU_CT=    # container number
EMU_HOST=  # container address, as the Proxmox host sees it
```

## Reach a server on this machine

```sh
emu adb reverse tcp:8080 tcp:8080   # the phone's 127.0.0.1:8080 is now port 8080 here
```

Run it again after each `emu connect`.

## Which device for what

- `phone` is API 36 with Google Play services. Android Auto is only a stub there. The real app, which the Desktop Head
  Unit needs, comes from the Play Store after a Google login.
- `car` is Android Automotive API 34 with Google's template host. It draws Car App Library screens without a login.
  It is a preview, not Android Auto: the host differs, and the app does not run on a phone.
  The test APK needs `androidx.car.app:app-automotive` and a `CarAppActivity` in place of `app-projected`.

## Good to know

- Android ignores `gps` and `track` until an app asks for the location.
- A new machine shows as `unauthorized` on the phone. Compare the key on the phone's screen with your own, then tap
  Allow. Through the container: `adb -s emulator-5554 shell input tap <x> <y>`. Then run `emu save` on a clean state.
- After `--cold`, System UI can hang for a minute. The snapshot does not have this problem.
- Graphics use `-gpu swiftshader`. Scrolling Settings gave 40 ms per frame, against 89 to 150 ms with `swangle`.

## Build the container again

Debian 13 with `/dev/kvm` for the group `kvm`, and the packages `openjdk-21-jdk-headless nftables socat`.
User `emu` in the group `kvm`, with the SDK in `~/sdk` and two devices:

| Name | Image | Profile |
|---|---|---|
| `phone` | `system-images;android-36;google_apis_playstore;x86_64` | `pixel_8`, 720x1600, density 280 |
| `car` | `system-images;android-34-ext9;android-automotive;x86_64` | `automotive_1024p_landscape` |

Both have `hw.ramSize=4G` and `hw.gpu.enabled=yes`. The emulator opens adb on localhost only, and `socat` passes it to the
container address. An nftables table `inet adb` must reject ports 5554 to 5585 for everyone except the Proxmox host.
`emu start` refuses to run without that table.
