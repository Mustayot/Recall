# Pronunciation status

Pronunciation playback and listening cards are disabled in the shipped app. Text study still displays the stored American IPA where available. The Android manifest still declares Internet permission, and the [network security configuration](../recall/app/src/main/res/xml/network_security_config.xml) disallows cleartext traffic. A declared permission does not mean the disabled playback feature makes network requests.

[`AudioFeatureGate`](../recall/app/src/main/kotlin/com/mustayot/recall/AudioFeatureGate.kt) gates the audio service, listening-card selection, background download work and UI entry points. The application host suite enables pronunciation code in its test JVM; live network probes remain opt-in. This is test coverage, not evidence of on-device audio quality or human listening review.

The listening policy distinguishes a verified match for the intended pronunciation from merely having an audio file. The [Flashdeck format](../recall/docs/flashdeck_manifest.md) preserves per-pronunciation associations and source and license metadata. Automatic format or source checks do not count as human listening review.

Re-enabling audio would require more than flipping the flag. The [study card](../recall/app/src/main/kotlin/com/mustayot/recall/ui/study/StudyScreen.kt) retains its IPA display but no longer renders playback controls on the back of the card. If playback returns, verify the UI and listening-card admission together, as well as actual playback on a device. The [historical sample matrix](../recall/app/src/main/assets/pronunciation/README.md) is evidence metadata, not a playback catalog.
