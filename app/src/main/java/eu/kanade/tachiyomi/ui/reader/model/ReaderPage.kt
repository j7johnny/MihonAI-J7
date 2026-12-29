package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.source.model.Page
import mihonai.app.ReaderTranslation
import java.io.InputStream

open class ReaderPage(
    index: Int,
    url: String = "",
    imageUrl: String? = null,
    stream: (() -> InputStream)? = null,
) : Page(index, url, imageUrl, null) {

    // MihonAI: every viewer reads the image from here, so this is the only place translation hooks into
    var stream: (() -> InputStream)? = stream
        get() = ReaderTranslation.wrap(this, field)

    open lateinit var chapter: ReaderChapter
}
