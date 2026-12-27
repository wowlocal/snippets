# ML Kit makes its registrars by reflection, by the names in the manifest. Its own rule keeps the
# classes only; R8 no longer takes that for their constructors, and then no scan could start.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
