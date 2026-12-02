# 0038: Live instance masks with RF-DETR-Seg; masks, detector and recalibration on by default

- 2026-12-01. Owner request: coloured object masks must be visible on the phone. Supersedes the SAM 2.1 path of issue #8 and the OFF defaults of ADR 0032 for these three features.
- Why SAM never showed anything: it needed prompts from ARCore planes, ran 5-10 s per image on the CPU while masks expired after 3 s, and the LiteRT GPU accelerator was not packaged (`litert-gpu` and the `libOpenCL` manifest entries were missing).
- Model: RF-DETR-Seg Nano (Apache-2.0), prompt-free, two LiteRT graphs, host maths in `InstanceDecoder` (JVM-tested). Identity and colour: `InstanceTracker` (rotation-warped boxes, remembered by direction). Display only; nothing is written to the bundle.
- Guidance and voice commands stay off by default and are user switches in Settings.
