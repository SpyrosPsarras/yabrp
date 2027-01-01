# What the rewrite of the live correction taught

On 30 and 31 December 2026 the tracker of 0.9.1 (`TripTracker.kt`, `ChargeStops.kt`) was changed in four rounds to repair its known limits. Each round repaired what it aimed at and lost something else. Version 10 went back to the tracker of 0.9.1. The code of the rewrite is on the local branch `one-way`. This page is for whoever tries again.

## The four rounds

| Round | What it did | What broke | The check that would have found it |
|---|---|---|---|
| 1, `285f5eb` | a skipped detour takes no energy | a phone that repeats its position in a tunnel looked like a skipped detour | drives without battery values and with a stuck position, compared with the true battery of the car |
| 2, `1c05d44` | the same, only from a fork and back, and only when there was no time for it | up to 20 points too good after a tunnel behind a passed charger, and no low warning | the tracker of the last release with the same samples: where the new one has more battery, the car must have it too |
| 3, `e946394` | one class takes all energy, and leaves a part out only when the car was seen all the time | after a restart, or a first position 80 m wrong, up to 14 points too good. On a road there and back the place followed the car backwards, and the arrival was up to 25 points too good, also with a dongle. A slow queue gave false warnings | the **arrival** against the true one, on roads there and back, with restarts as the app does them and with wrong first positions |
| 4, `65ba41b`, never released | nothing is left out any more | a stop in a garage on a road there and back: up to 36 points too low. The last release has 1 | the comparison with the last release in both directions: too good **and** too low, and false warnings |

One check finds all four: `Shadow.kt`. It did not exist before the fifth try.

## What was wrong in the method

- The tests compared the battery **now**. A driver is warned by the **arrival**, and a wrong place on the road changes only that.
- The random drives had the roads that we thought of. Each review brought a new one: a tunnel behind a charger, a road there and back, a restart on the way back.
- Three rules in a row said "the car cannot have driven that". Each was wrong in a case that nobody had thought of. A conclusion of the tracker must never give energy back. Only a value of the car or the driver may.
- Too much battery strands people, so all eyes were on that side. Too little gives false warnings, and who gets many of them ignores the true one.
- The last release was the yardstick only from the second review on. It must be there from the first line.

## Which limits of 0.9.1 are worth another try

They are listed in `development.md`. In this order, each alone, each with a name in `Shadow.kt`:

1. **A restart when nobody ever told a battery** (up to 20 points too good). The app writes down every 10 seconds where the tracker is and what it thinks, and a new tracker goes on from there (`left` and `goOnFrom` on `one-way`). It touches neither the place nor the energy while driving. In 56 drives with a restart it was 0.2 points off at most, and 0.9.1 up to 16.
2. **Beside the road and back without a value** (8 points too good for 10 km). Count the way beside the road while the car is seen there. It only takes energy, so it cannot strand anybody.
3. **Turning round after a long descent** (up to 8 points too good). The climb back counts. It only takes energy too. The danger is the wrong place on a road there and back, so the arrival must be checked there.
4. **One wrong value after a long silence.** A jump up that no charge explains needs a second value. The price is that a true one counts one value later.
5. **The way back from a place of the driver counts twice** (too low). It needs a choice between two parts of the same road, and that is what went wrong in round 3. Only right after a stop at the place, where the plan itself says which part comes next.

Not worth it: the energy of a skipped detour. No rule can know it. The honest way is to ask the driver once for his battery.

## Rules for the next try

- `Shadow.kt` first. A change gets a name there, and no warning of the last release may be missing or later.
- The arrival against the truth at each sample, on both sides, in at least 2,000 random drives.
- One limit for each version. No restructuring in the same step.
- When a rule needs a third exception, drop it.
