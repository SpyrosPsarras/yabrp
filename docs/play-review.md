# What a Play review still needs

Google checks an app for Android Auto by hand against its [car app quality](https://developer.android.com/docs/quality-guidelines/car-app-quality) rules, read on 2026-12-27. For a navigation app the rules of tier 2 and 3 must hold. **Car** means the emulator with Android Automotive, which draws the same templates. **Test** is a unit test. Nobody has seen yabrp in a real Android Auto yet.

## The rules

| Rule | yabrp | Seen |
|---|---|---|
| NF-1 turn by turn | Own turns from the road server | Car |
| NF-2 only the map on the map | Turns, lanes and arrival are in the template | Car |
| NF-3 turn notifications | With arrow and distance, as a banner in the last 300 m while another page is open | Car, Test |
| NF-4 next turn for the display behind the wheel | Turn, distance, next stop, with the shapes that a display can draw itself | Car, as data |
| NF-5 quiet when another app navigates | No turns, no voice, no display. The battery goes on. "Give turns" takes them back | Car, with a second copy of yabrp as the other app |
| NF-6 "navigate to" from other apps | Words, positions, add a stop, directions, end, mute. The rest says that it cannot. Also when yabrp was closed | Car, Test |
| NF-7 test drive | A simulated drive at 5x along the plan | Test |
| VC-1 Assistant and Gemini | Through NF-6 | No |
| DD-1 the voice channel for navigation | Only turns. Warnings use the channel for notifications | Test only of the text |
| MR-1 light and dark map | Follows the car | Car |
| VI-1 look at the phone only when parked | On each page that needs the phone. The permission can only be asked while parked | Car |
| AC-1 at most five steps | The longest way is first page, search, planning, plan, drive. Long lists stop at the fourth page | Car |
| SA-1, ST-1, AD-1, IU-1 | No animation, no moving text, no advertisement, only icons | Car |
| DR-1 to DR-3 answer in 2 s, start and load in 10 s | The start and each tap are fast. A new long trip can take over a minute. Meanwhile the car shows at once the seconds and Cancel, and within seconds the road, its time without charging and a first charger as an estimate (`~`) on the list and the map. The titles stay, so each change is a refresh and no step | Car for the plan, Test for the waiting |

## What is open

1. **Try it in a real car**: voice and warnings over the speakers, the display behind the wheel, the Assistant, and above all **a drive that starts with the phone locked in a pocket**. On the emulated phone Android refused the service that keeps GPS on, when a drive started in the background. The car session now binds that service while the car shows yabrp, as Google's sample does, and a drive from the car makes it a foreground service ([development.md](development.md#the-drive-in-the-app)). Tests cover the code, not Android's decision. If a real car still says "Open yabrp on the phone once", Android Auto does not count its screen as yabrp in front, and only the background location would help.
2. **Long planning.** The car shows what it knows within seconds (DR-3 above). A reviewer may still wait a minute for the whole plan, so a trip of the review should be a short one.
3. **A server for the reviewer.** Without one yabrp shows only its first page. Google asks for a login or a test address in the Play Console.
4. **For Play itself:** the final app ID (design Q4), our own signature key, a privacy policy, the data safety form, and the forms for precise location and for the two kinds of foreground service, with a short video.
5. **Not needed, but Google likes it:** NF-9, our map on the display behind the wheel.
