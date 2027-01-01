package io

import core.io.UfData
import core.io.Vprx
import core.model.FeatureConfig
import core.model.ImportParams
import helpers.assertMatchesSnapshot
import helpers.fixtureFile
import helpers.readZipEntryTexts
import helpers.toFile
import helpers.toUfDataJson
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlin.test.Test

@OptIn(DelicateCoroutinesApi::class)
class VprxSnapshotTest {
    @Test
    fun testExportGolden() =
        GlobalScope.promise {
            val source = UfData.parse(fixtureFile("export_source.ufdata"), ImportParams())
            val result = Vprx.generate(source, listOf(FeatureConfig.ConvertPitch))
            assertMatchesSnapshot("vprx_export.txt", result.blob.readZipEntryTexts())
        }

    @Test
    fun testReimportSnapshot() =
        GlobalScope.promise {
            val source = UfData.parse(fixtureFile("export_source.ufdata"), ImportParams())
            val result = Vprx.generate(source, listOf(FeatureConfig.ConvertPitch))
            val reimported = Vprx.parse(result.blob.toFile("sample.vprx"), ImportParams())
            assertMatchesSnapshot("vprx_import.ufdata", reimported.toUfDataJson())
        }
}
