package com.patrisius.cahaya.ui;

/** v1.46.0: one music track (a YouTube video) for Cahaya's
 *  built-in music player. Parcelable so the queue can cross into
 *  the MusicService, which runs in its own process. */
public class MusicTrack implements android.os.Parcelable {
    public final String videoId;
    public final String title;
    public final String artist;
    public final int durationSec;
    public final String thumbnail;

    public MusicTrack(String videoId, String title, String artist,
                      int durationSec, String thumbnail) {
        this.videoId = videoId == null ? "" : videoId;
        this.title = title == null || title.isEmpty() ? videoId : title;
        this.artist = artist == null ? "" : artist;
        this.durationSec = durationSec;
        this.thumbnail = thumbnail == null ? "" : thumbnail;
    }

    protected MusicTrack(android.os.Parcel in) {
        videoId = in.readString();
        title = in.readString();
        artist = in.readString();
        durationSec = in.readInt();
        thumbnail = in.readString();
    }

    @Override public void writeToParcel(android.os.Parcel dest, int flags) {
        dest.writeString(videoId);
        dest.writeString(title);
        dest.writeString(artist);
        dest.writeInt(durationSec);
        dest.writeString(thumbnail);
    }

    @Override public int describeContents() { return 0; }

    public static final android.os.Parcelable.Creator<MusicTrack> CREATOR =
            new android.os.Parcelable.Creator<MusicTrack>() {
                @Override public MusicTrack createFromParcel(android.os.Parcel in) {
                    return new MusicTrack(in);
                }

                @Override public MusicTrack[] newArray(int size) {
                    return new MusicTrack[size];
                }
            };

    /** "3:45", "1:02:30", or "" when unknown. */
    public String durationText() {
        if (durationSec <= 0) return "";
        int h = durationSec / 3600;
        int m = (durationSec % 3600) / 60;
        int s = durationSec % 60;
        if (h > 0) return h + ":" + String.format("%02d", m)
                + ":" + String.format("%02d", s);
        return m + ":" + String.format("%02d", s);
    }

    /** "Title — Artist", or just the title when there is no artist. */
    public String displayLine() {
        if (artist == null || artist.isEmpty()) return title;
        return title + " — " + artist;
    }
}
