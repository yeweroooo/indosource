package org.koitharu.kotatsu.parsers

import org.koitharu.kotatsu.parsers.core.MangaParserWrapper
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.id.legacy.AinzScansParser
import org.koitharu.kotatsu.parsers.site.id.legacy.ApKomikParser
import org.koitharu.kotatsu.parsers.site.id.legacy.AsuraScansParser
import org.koitharu.kotatsu.parsers.site.id.legacy.CosmicToonsParser
import org.koitharu.kotatsu.parsers.site.id.legacy.IkiruParser
import org.koitharu.kotatsu.parsers.site.id.legacy.KiryuuParser
import org.koitharu.kotatsu.parsers.site.id.legacy.KomikuParser
import org.koitharu.kotatsu.parsers.site.id.legacy.LumosKomikParser
import org.koitharu.kotatsu.parsers.site.id.legacy.MGKomikParser
import org.koitharu.kotatsu.parsers.site.id.legacy.MangaDexParser
import org.koitharu.kotatsu.parsers.site.id.legacy.ManhwaIndoParser
import org.koitharu.kotatsu.parsers.site.id.legacy.SekteKomikParser
import org.koitharu.kotatsu.parsers.site.id.legacy.ShinigamiParser
import org.koitharu.kotatsu.parsers.site.id.legacy.VoratoonParser
import org.koitharu.kotatsu.parsers.site.id.legacy.WeebCentralParser
import org.koitharu.kotatsu.parsers.site.id.legacy.WestmangaParser

public fun newParser(source: MangaParserSource, context: MangaLoaderContext): MangaParser {
    val parser: MangaParser = when (source) {
        MangaParserSource.MGKOMIK -> MGKomikParser(context)
        MangaParserSource.SHINIGAMI -> ShinigamiParser(context)
        MangaParserSource.KIRYUU -> KiryuuParser(context)
        MangaParserSource.KOMIKU -> KomikuParser(context)
        MangaParserSource.APKOMIK -> ApKomikParser(context)
        MangaParserSource.IKIRU -> IkiruParser(context)
        MangaParserSource.COSMICTOONS -> CosmicToonsParser(context)
        MangaParserSource.WESTMANGA -> WestmangaParser(context)
        MangaParserSource.AINZSCANS -> AinzScansParser(context)
        MangaParserSource.LUMOSKOMIK -> LumosKomikParser(context)
        MangaParserSource.ASURASCANS -> AsuraScansParser(context)
        MangaParserSource.MANHWAINDO -> ManhwaIndoParser(context)
        MangaParserSource.SEKTEKOMIK -> SekteKomikParser(context)
        MangaParserSource.VORATOON -> VoratoonParser(context)
        MangaParserSource.MANGADEX -> MangaDexParser(context)
        MangaParserSource.WEEBCENTRAL -> WeebCentralParser(context)
    }
    check(parser.source == source) {
        "Cannot instantiate manga parser: ${source.name} mapped to ${parser.source}"
    }
    return MangaParserWrapper(parser)
}