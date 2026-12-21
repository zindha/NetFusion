# Keep entry points referenced from the manifest.
-keep class com.dzynova.netfusion.NetFusionApp { *; }
-keep class com.dzynova.netfusion.ui.MainActivity { *; }
-keep class com.dzynova.netfusion.service.DownloadService { *; }

# Gson models
-keep class com.dzynova.netfusion.model.** { *; }
-keepattributes Signature
-keepattributes *Annotation*
