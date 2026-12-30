package pl.openfilepower

import androidx.exifinterface.media.ExifInterface
import java.io.File

/** Usuwanie miejsca wykonania ze zdjęcia przed udostępnieniem. */
object PhotoLocation {
    private val gps = listOf(
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_AREA_INFORMATION, ExifInterface.TAG_GPS_PROCESSING_METHOD, ExifInterface.TAG_GPS_MAP_DATUM, ExifInterface.TAG_GPS_VERSION_ID,
        ExifInterface.TAG_GPS_DEST_LATITUDE, ExifInterface.TAG_GPS_DEST_LATITUDE_REF, ExifInterface.TAG_GPS_DEST_LONGITUDE, ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
        ExifInterface.TAG_GPS_DEST_BEARING, ExifInterface.TAG_GPS_DEST_BEARING_REF, ExifInterface.TAG_GPS_DEST_DISTANCE, ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF, ExifInterface.TAG_GPS_TRACK, ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_GPS_SPEED, ExifInterface.TAG_GPS_SPEED_REF, ExifInterface.TAG_GPS_SATELLITES, ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_MEASURE_MODE, ExifInterface.TAG_GPS_DOP, ExifInterface.TAG_GPS_DIFFERENTIAL, ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
    )
    private fun located(e: ExifInterface) = gps.any { it != ExifInterface.TAG_GPS_VERSION_ID && e.getAttribute(it) != null } || xmpLocated(e)
    private fun xmpLocated(e: ExifInterface) = e.getAttributeBytes(ExifInterface.TAG_XMP)?.let { String(it, Charsets.ISO_8859_1).contains("GPS", true) } == true

    /** Zmienia [file] w miejscu. Gdy formatu nie da się poprawić (np. HEIC, RAW), a zdjęcie ma lokalizację – błąd zamiast cichego jej wysłania. */
    fun strip(file: File) {
        val exif = try { ExifInterface(file) } catch (e: java.io.IOException) { return }
        if (!located(exif)) return
        val failed = "Nie można usunąć lokalizacji z ${file.name}. Zapisz zdjęcie jako JPEG albo wyłącz usuwanie lokalizacji w ustawieniach."
        gps.forEach { exif.setAttribute(it, null) }
        if (xmpLocated(exif)) exif.setAttribute(ExifInterface.TAG_XMP, null)
        try { exif.saveAttributes() } catch (e: Exception) { throw IllegalStateException(failed, e) }
        check(!located(ExifInterface(file))) { failed }
    }
}
