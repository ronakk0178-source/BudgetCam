# BudgetCam
Open in Android Studio (JDK 17) and let it set up Gradle 8.9+ (the wrapper is not included). Not yet compiled or device-tested.

Real: capability gate, GL flat/LUT/zebra/peaking, histogram, audio meter, H.264 recording, burst alignment + fusion + denoise.
Stub: portrait segmentation (`stubSegmenter`, not wired to the UI). Not included: HEVC, RAW, 10-bit.
"Flat" is an 8-bit tone curve, not true log. LUTs affect preview and video, not stills.

## Checklist (Realme P4 Lite)
1. Fresh install: deny, then allow camera and mic.
2. Status line shows the hardware level; unsupported Manual/fps chips are greyed out.
3. Preview and recorded video have correct orientation and aspect ratio.
4. Zebra/peaking show on screen but not in the saved video.
5. Import 17- and 33-point .cube files, plus a broken one.
6. Record 10 minutes: check dropped frames, heat, audio sync.
7. Check saved resolution, fps and bitrate with MediaInfo.
8. Run HDR five times in a row; watch memory in Profiler, check ghosting and merge time.
9. Fill storage to under 500 MB: recording and HDR should refuse.
10. Background and resume while recording.
