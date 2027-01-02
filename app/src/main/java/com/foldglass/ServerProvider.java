package com.foldglass;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;

import java.util.concurrent.CopyOnWriteArraySet;

/** Receives the helper's binder. Only the shell user may call it. */
public final class ServerProvider extends ContentProvider {
    static volatile IGlassServer server;
    static final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final IBinder ALIVE = new Binder();

    static void changed() { MAIN.post(() -> { for (Runnable r : listeners) r.run(); }); }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (Binder.getCallingUid() != Process.SHELL_UID) throw new SecurityException("shell only");
        IBinder b = extras == null ? null : extras.getBinder("server");
        if ("clues".equals(method) && extras != null) { History.clues(getContext(), extras); return null; }
        if (!"attach".equals(method) || b == null) return null;
        try {
            IGlassServer s = IGlassServer.Stub.asInterface(b);
            b.linkToDeath(() -> { if (server == s) { server = null; History.died(getContext()); changed(); } }, 0);
            s.linkClient(ALIVE);
            History.attached(getContext(), extras.getLong("started"));
            server = s;
            changed();
        } catch (RemoteException ignored) { }
        return null;
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
