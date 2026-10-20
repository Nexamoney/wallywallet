package org.nexa.assets

import android.content.Context
import info.bitcoinunlimited.www.wally.NftDocumentsProvider
import info.bitcoinunlimited.www.wally.wallyAndroidApp
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.source
import org.nexa.libnexakotlin.GroupId
import org.nexa.libnexakotlin.androidContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

actual fun inflateRfc1951(compressedBytes: ByteArray, expectedfinalSize: Long): ByteArray
{
    // expectedfinalSize comes from the zip header, which anyone can write, so do not allocate it: inflate in pieces and stop if it goes past it
    if (expectedfinalSize < 0 || expectedfinalSize > MAX_INFLATED_FILE_SIZE) throw Exception("inflate size $expectedfinalSize out of range")
    val inf = okio.Inflater(true)  // true means do not wrap in the gzip header
    val ba = readInflatedCapped(okio.InflaterSource(Buffer().write(compressedBytes), inf), expectedfinalSize)
    if (ba.size.toLong() != expectedfinalSize) throw Exception("inflate wrong size")
    return ba
}

object AndroidAssetManagerStorage:AssetManagerStorage
{
    override fun storeAssetFile(filename: String, data: ByteArray): String
    {
        val context = androidContext

        val dir = context!!.getDir("asset", Context.MODE_PRIVATE)
        val file = File(dir, filename)
        FileOutputStream(file).use {
            it.write(data)
        }
        if (filename.endsWith(".zip")) NftDocumentsProvider.notifyChanged(context)
        return file.absolutePath
    }
    override fun loadAssetFile(filename: String): Pair<String, EfficientFile>
    {
        if (DBG_NO_ASSET_CACHE) throw Exception()
        val context = androidContext
        val dir = context!!.getDir("asset", Context.MODE_PRIVATE)
        val file = File(dir, filename)
        val name = file.absolutePath
        val ef = EfficientFile(name.toPath(), FileSystem.SYSTEM)
        return Pair(name, ef)
    }

    /** delete a particular asset file */
    override fun deleteAssetFile(filename: String)
    {
        val context = androidContext
        val dir = context!!.getDir("asset", Context.MODE_PRIVATE)
        val file = File(dir, filename)
        file.delete()
        if (filename.endsWith(".zip")) NftDocumentsProvider.notifyChanged(context)
    }

    /** delete all asset files */
    override fun deleteAssetFiles()
    {
        val context = androidContext
        val dir = context!!.getDir("asset", Context.MODE_PRIVATE)
        val files = dir.listFiles()
        for (f in files)
            f.delete()
        NftDocumentsProvider.notifyChanged(context)
    }

    override fun setExportedAssetFiles(files: Map<String, NftExport>)
    {
        val context = androidContext!!
        if (NftDocumentsProvider.writeExports(context.getDir("asset", Context.MODE_PRIVATE), files))
        {
            NftDocumentsProvider.pruneThumbnails(context, files.keys.map { it.substringBeforeLast('.') }.toSet())
            NftDocumentsProvider.notifyChanged(context)
        }
    }

    override fun storeCardFile(filename: String, data: ByteArray): String
    {
        val context = androidContext

        context!!.openFileOutput(filename, Context.MODE_PRIVATE).use {
            it.write(data)
        }
        val path =  context.filesDir.toString() + File.separator + filename
        return path
    }

    override fun loadCardFile(filename: String): Pair<String, ByteArray>
    {
        if (DBG_NO_ASSET_CACHE) throw Exception()
        val localname = if (filename.startsWith("file://")) filename.drop(7) else filename
        val file = File(localname)
        val name = file.absolutePath
        FileInputStream(file).use {
            return Pair(name, it.readBytes())
        }
    }

    override fun cacheNftMedia(groupId: GroupId, media: Pair<String?, ByteArray?>): Pair<String?, ByteArray?>
    {
        val cacheDir = androidContext!!.cacheDir
        var uriStr = media.first
        var b = media.second
        if (b != null)
        {
            // Choose to always cache the file regardless of whether we also hold onto its bytes
            if (true) // if ((b.size > MAX_UNCACHED_FILE_SIZE) || (uriStr!=null && isVideo(uriStr)))
            {
                val result = canonicalSplitExtension(uriStr)
                if (result == null) return Pair(uriStr, b)  // never going to happen because uriStr != null
                val (fnoext, ext) = result
                File.createTempFile(groupId.toStringNoPrefix() + "_" + fnoext, ext, cacheDir)
                val f = File(cacheDir, groupId.toStringNoPrefix() + "_" + fnoext + "." + ext)
                uriStr = f.absolutePath
                f.writeBytes(b)
                if (b.size > MAX_UNCACHED_FILE_SIZE) b = null  // We want to load this from cache file so don't save the bytes
            }
        }
        return Pair(uriStr, b)
    }
}


actual fun assetManagerStorage(): AssetManagerStorage = AndroidAssetManagerStorage