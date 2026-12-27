-keep class eu.kanade.tachiyomi.source.model.** { public protected *; }
-keep class eu.kanade.tachiyomi.source.online.** { public protected *; }
-keep class eu.kanade.tachiyomi.source.** extends eu.kanade.tachiyomi.source.Source { public protected *; }
# 与上游 SY 445dfe8cab 对齐：页预览接口与模型不能被 R8 合并/裁构造器，否则外部扩展无法实例化
-keep class eu.kanade.tachiyomi.source.PagePreviewSource { public protected *; }
-keep class eu.kanade.tachiyomi.source.PagePreviewPage { public protected *; }
-keep class eu.kanade.tachiyomi.source.PagePreviewInfo { public protected *; }

-keep,allowoptimization class eu.kanade.tachiyomi.util.JsoupExtensionsKt { public protected *; }

-keep class exh.metadata.** { public protected *; }