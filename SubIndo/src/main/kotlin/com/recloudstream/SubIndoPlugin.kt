package com.recloudstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SubIndoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Layarkaca21Provider())
        registerMainAPI(CgvindoProvider())
        registerMainAPI(BioskopkerenProvider())
        registerMainAPI(Dutamovie21Provider())
        registerMainAPI(Indomax21Provider())
        registerMainAPI(Pusatfilm21Provider())
        registerMainAPI(IqcomProvider())

        registerExtractorAPI(PutarinExtractor())
        registerExtractorAPI(KotakajaibExtractor())
        registerExtractorAPI(AbyssPlayerExtractor())
        registerExtractorAPI(SuperplayerExtractor())
        registerExtractorAPI(VidhideOrgExtractor())
    }
}
