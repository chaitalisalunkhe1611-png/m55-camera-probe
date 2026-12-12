# JNI uses the Java_com_m55_camera_night_* names, not RegisterNatives.
-keepclasseswithmembers,includedescriptorclasses class com.m55.camera.night.** {
    native <methods>;
}
# ML Kit supplies consumer rules in its AAR.
