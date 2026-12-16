package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HostReflectionTest {

    class FakePlaybackItem

    class FakeViewModel {
        fun loadLyrics(item: FakePlaybackItem) {
            // test fixture: Kotlin Unit compiles to void
        }
    }

    class FakeSongInfo {
        class SongInfoPtr
    }

    class FakeParser {
        fun songInfoFromTTML(ttml: String): FakeSongInfo.SongInfoPtr? = null
    }

    class Anchor {
        @JvmField
        var ptr: FakeSongInfo.SongInfoPtr? = null
    }

    class FakeFragment {
        fun A2(flag: Boolean) {}
        fun E2(flag: Boolean) {}
        fun refreshOne(ptr: FakeSongInfo.SongInfoPtr) {}
        fun refreshTwo(ptr: FakeSongInfo.SongInfoPtr) {}
    }

    class FakeFragmentWithOnlySignature {
        fun updateEligibility(flag: Boolean) {}
    }

    class FakeLiveData

    object FakeExtensions {
        @JvmStatic
        fun renamedPublisher(data: FakeLiveData, value: Any) {}
    }

    class FakeViewModelWithLiveData {
        @JvmField
        var mLyricsResult: Any? = null
    }

    class FakeViewModelWithGetter {
        private val result = Any()
        fun getLyricsResult(): Any = result
    }

    class CountingClassLoader(parent: ClassLoader) : ClassLoader(parent) {
        var loadCalls = 0
            private set

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            loadCalls++
            return super.loadClass(name, resolve)
        }
    }

    @Test
    fun findClassCachesPerClassLoader() {
        val loader = CountingClassLoader(HostReflectionTest::class.java.classLoader!!)
        val name = FakePlaybackItem::class.java.name
        val first = HostReflection.findClass(name, loader)
        val second = HostReflection.findClass(name, loader)
        assertNotNull(first)
        assertSame(first, second)
        assertEquals(1, loader.loadCalls)
    }

    @Test
    fun lyricsMethodsResolveBySignature() {
        val load = HostReflection.lyricsLoadMethod(FakeViewModel::class.java, FakePlaybackItem::class.java)
        assertNotNull(load)
        assertEquals("loadLyrics", load!!.name)

        val parse = HostReflection.lyricsParseMethod(FakeParser::class.java, FakeSongInfo.SongInfoPtr::class.java)
        assertNotNull(parse)
        assertEquals("songInfoFromTTML", parse!!.name)
    }

    @Test
    fun songInfoPtrFallsBackToReferencedNestedType() {
        val loader = HostReflectionTest::class.java.classLoader!!
        val ptr = HostReflection.songInfoPtr(loader, Anchor::class.java)
        assertEquals(FakeSongInfo.SongInfoPtr::class.java, ptr)
    }

    @Test
    fun eligibilityPrefersKnownCallbackAndFallsBackToSignature() {
        val known = HostReflection.lyricsFragmentEligibilityMethod(FakeFragment::class.java)
        assertNotNull(known)
        assertEquals("E2", known!!.name)

        val fallback = HostReflection.lyricsFragmentEligibilityMethod(
            FakeFragmentWithOnlySignature::class.java
        )
        assertNotNull(fallback)
        assertEquals("updateEligibility", fallback!!.name)

        val fragment = FakeFragment()
        val invoked = HostReflection.invokeLyricsFragmentEligibility(fragment, true)
        assertEquals("E2", invoked?.name)
    }

    @Test
    fun songRefreshMethodsMatchAllOverloadsIgnoringNames() {
        val methods = HostReflection.songInfoRefreshMethods(
            FakeFragment::class.java,
            FakeSongInfo.SongInfoPtr::class.java
        )
        assertEquals(setOf("refreshOne", "refreshTwo"), methods.map { it.name }.toSet())
    }

    @Test
    fun publisherMethodMatchesByParameterTypesWithoutName() {
        val method = HostReflection.lyricsPublisherMethod(
            FakeExtensions::class.java,
            FakeLiveData::class.java
        )
        assertNotNull(method)
        assertEquals("renamedPublisher", method!!.name)
    }

    @Test
    fun lyricsResultLiveDataUsesGetterThenField() {
        val fieldVm = FakeViewModelWithLiveData()
        val expected = Any()
        fieldVm.mLyricsResult = expected
        assertSame(expected, HostReflection.lyricsResultLiveData(fieldVm))

        val getterVm = FakeViewModelWithGetter()
        assertTrue(HostReflection.lyricsResultLiveData(getterVm) != null)
    }
}
