/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the covers Android Auto shows
 *
 * Copyright (C) 2026 EvTheFuture
 * https://github.com/EvTheFuture/MurekaPlayer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package dev.evthefuture.murekaplayer;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

// The covers in the lists on a car's screen. Android Auto takes a picture
// only from an app's own provider, not from the internet, so each cover's
// address there leads here, and it comes from the cover cache, fetched from
// Mureka first when it is not kept. Only the apps the lists are for are
// answered, and only for Mureka's pictures
public class AutoCovers extends ContentProvider {

    private static final String AUTHORITY_END = ".autocovers";

    // The address a cover has here, null for none
    static Uri uriOf(Context c, String cover) {

        if (!Mureka.isUrl(cover)) {
            return null;
        }

        return new Uri.Builder().scheme("content").authority(c.getPackageName() + AUTHORITY_END).appendPath("cover")
            .appendQueryParameter("u", cover).build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {

        Context c = getContext();

        if (c == null || !"r".equals(mode)) {
            throw new FileNotFoundException("only for reading");
        }

        if (!AutoService.trusted(c, getCallingPackage(), Binder.getCallingUid())) {
            throw new SecurityException("not for this app");
        }

        String url = uri.getQueryParameter("u");

        if (!Mureka.isUrl(url)) {
            throw new FileNotFoundException("not a cover");
        }

        CoverCache.init(c);

        // As this app from here on, the file is its own
        long who = Binder.clearCallingIdentity();

        try {

            File f = CoverCache.get(url);

            if (f == null) {
                throw new FileNotFoundException("the cover could not be had");
            }

            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        } finally {
            Binder.restoreCallingIdentity(who);
        }
    }

    @Override
    public String getType(Uri uri) {
        return "image/*";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
