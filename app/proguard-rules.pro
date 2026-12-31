# JNI uses the Java_com_m55_camera_night_* names, not RegisterNatives.
-keepclasseswithmembers,includedescriptorclasses class com.m55.camera.night.** {
    native <methods>;
}
# Pass-9 release hardening: QueueManifest JSON and persisted preferences
# store enum constant names; keep them stable under R8 renaming.
-keepclassmembers enum com.m55.camera.engine.QueueKind { *; }
-keepclassmembers enum com.m55.camera.engine.JobState { *; }
-keepclassmembers enum com.m55.camera.engine.ColorLook { *; }
-keepclassmembers enum com.m55.camera.engine.CaptureMode { *; }
-keepclassmembers enum com.m55.camera.engine.CaptureFormat { *; }
# ML Kit supplies consumer rules in its AAR.
