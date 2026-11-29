package com.mahirxspencer.pixelvolumemixer

import android.os.Parcel
import android.os.Parcelable

data class ActiveAudioApp(
    val uid: Int,
    val packageName: String,
    val appName: String,
    val activePlayerCount: Int
) : Parcelable {

    private constructor(parcel: Parcel) : this(
        uid = parcel.readInt(),
        packageName = parcel.readString() ?: "",
        appName = parcel.readString() ?: "",
        activePlayerCount = parcel.readInt()
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeInt(uid)
        parcel.writeString(packageName)
        parcel.writeString(appName)
        parcel.writeInt(activePlayerCount)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<ActiveAudioApp> {
        override fun createFromParcel(parcel: Parcel): ActiveAudioApp = ActiveAudioApp(parcel)
        override fun newArray(size: Int): Array<ActiveAudioApp?> = arrayOfNulls(size)
    }
}
