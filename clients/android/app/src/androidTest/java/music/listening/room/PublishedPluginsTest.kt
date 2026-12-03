package music.listening.room

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PublishedPluginsTest {
    @Test fun listsPublishedVersionsAcrossBuildsAndCapabilities() {
        val catalog = JSONObject("""{"engines":[
            {"id":"worker","version":"2","architecture":"amd64","capabilities":["search","fetch"]},
            {"id":"worker","version":"2","architecture":"arm64","capabilities":["search","fetch"]},
            {"id":"sharing","version":"3","capabilities":["share"]},
            {"id":"worker","version":"1","capabilities":["future-capability"]},
            {"id":"other","version":"1"}
        ]}""")
        assertEquals(listOf(
            PublishedPlugin("other", "1", emptyList()),
            PublishedPlugin("sharing", "3", listOf("share")),
            PublishedPlugin("worker", "1", listOf("future-capability")),
            PublishedPlugin("worker", "2", listOf("search", "fetch"))
        ), publishedPlugins(catalog))
    }

    @Test fun emptyCatalogListsNoPlugins() {
        assertEquals(emptyList<PublishedPlugin>(), publishedPlugins(JSONObject("""{"engines":[]}""")))
    }

    @Test(expected = JSONException::class) fun malformedCatalogIsAnError() {
        publishedPlugins(JSONObject("""{"available":[]}"""))
    }
}
