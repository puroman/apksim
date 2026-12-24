# Wear Compose crown and ambient check

From the repository root, with Android SDK 37 and the runtime built:

```sh
(cd testapks/wearapp && ../composeapp/gradlew assembleDebug)
apk=testapks/wearapp/build/outputs/apk/debug/wearapp-debug.apk
scripts/wear-check.sh "$apk" work/wear
WEAR_MODERN=1 scripts/wear-check.sh "$apk" work/wear-modern
WEAR_BUTTONS=1 scripts/wear-check.sh "$apk" work/wear-buttons
```

The default activity uses the wearable shared library. The second run needs a runtime
with the wear-sdk activity ambient API. Both activities use Wear Compose's own
`TransformingLazyColumn` focus and rotary handling. Neither needs a companion or GMS.

These two launch a fresh watch, scroll away from the first row, enter ambient,
wake to the same frame and scroll back.

The third run shows what `androidx.wear.input.WearableButtons` says of the watch's
hardware buttons, presses each, and reads the crown through the older
`com.google.android.support:wearable` library.

Each run saves PNGs and control replies at each step. Pass a Linux image as the third
argument to test it instead of the local runtime.

`MeasureActivity`, `ExerciseActivity` and `PassiveActivity` use Health Services' client; `scripts/health-services-check.sh "$apk" work/health` drives them.

The app also has five tiles, drawn by apksim's tile host:

```sh
scripts/build-tile-host.sh
scripts/wear-tile-check.sh "$apk" work/wear-tile
```
