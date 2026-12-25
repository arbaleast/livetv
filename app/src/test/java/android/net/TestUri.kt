package android.net

import android.os.Parcel
import android.os.Parcelable

/**
 * 纯 JVM 单测用 Uri 替身：android.jar 桩的 `Uri.parse()` 在 JVM 下抛 "not mocked"，
 * 且 `Uri()` 构造器为包可见，因此在 `android.net` 包下提供只实现 `toString()` 的最小替身。
 */
internal class TestUri(private val raw: String) : Uri() {
    override fun isHierarchical(): Boolean = true
    override fun isRelative(): Boolean = false
    override fun getScheme(): String = raw.substringBefore("://")
    override fun getSchemeSpecificPart(): String = raw.substringAfter("://")
    override fun getEncodedSchemeSpecificPart(): String = schemeSpecificPart
    override fun getAuthority(): String = raw.substringAfter("://").substringBefore('/')
    override fun getEncodedAuthority(): String = authority
    override fun getUserInfo(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getHost(): String = authority.substringAfterLast('@').substringBefore(':')
    override fun getPort(): Int = -1
    override fun getPath(): String = ""
    override fun getEncodedPath(): String = ""
    override fun getQuery(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getFragment(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getPathSegments(): List<String> = emptyList()
    override fun getLastPathSegment(): String? = null
    override fun toString(): String = raw
    override fun buildUpon(): Uri.Builder = throw UnsupportedOperationException()
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = Unit

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<TestUri> = object : Parcelable.Creator<TestUri> {
            override fun createFromParcel(source: Parcel): TestUri = TestUri("")
            override fun newArray(size: Int): Array<TestUri?> = arrayOfNulls(size)
        }
    }
}
