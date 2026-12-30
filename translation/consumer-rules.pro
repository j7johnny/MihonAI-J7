# 原生程式碼（JNI）會依名稱尋找這些類別
-keep class ai.onnxruntime.** { *; }
-keep class com.geniex.sdk.** { *; }
-keepclasseswithmembers class mihonai.translation.llm.LlamaNative { native <methods>; }

# ML Kit 依 manifest 裡的名稱建立這些類別；它自己附的規則沒有寫到建構子，新版 R8 會把建構子刪掉
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
