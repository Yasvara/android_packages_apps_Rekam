/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam;

import android.os.SharedMemory;
import android.view.Surface;
import org.yasvara.rekam.AudioSource;
import org.yasvara.rekam.IRekamCallback;
import org.yasvara.rekam.RecordRequest;
import org.yasvara.rekam.RekamState;

/**
 * Rekam engine control. Callers need org.yasvara.rekam.permission.CONTROL.
 * Append new methods at the end: clients carry their own copy of this interface.
 */
interface IRekam {
    RekamState getState();
    /** Starts a recording; ignored while one is running. */
    void start(in RecordRequest request);
    void stop();
    void registerCallback(IRekamCallback callback);
    void unregisterCallback(IRekamCallback callback);

    /**
     * The meter page, read-only (org.yasvara.rekam.core.MeterReader): peak and RMS per
     * AudioSource.slot (the master's is last), updated every mixed block while the graph runs.
     */
    SharedMemory meters();
    /** Runs the audio graph (meters, strips) while [token] lives and [watching]; for visible UI. */
    void watchAudio(IBinder token, boolean watching);
    /** Applies a strip's fader, filters and mute (matched by id); they apply live and stick. */
    void setSource(in AudioSource source);
    /** Merges an app strip back into Desktop Audio; it stays merged when the app plays again. */
    void removeSource(String id);
    void setPaused(boolean paused);
    /** Stores the quality fields of [request] as what the next recording uses. */
    void setDefaults(in RecordRequest request);
    /** Opens or closes Mic/Aux; applies live and sticks. */
    void setMic(boolean open);
    /**
     * Shows what is being recorded in [surface] while [token] lives, or the screen when nothing
     * is; null ends it.
     */
    void setPreview(IBinder token, in @nullable Surface surface, int width, int height);
    /** The scene collection, encoded by org.yasvara.rekam.core.scene.Collection. */
    String getScenes();
    /** Replaces the collection, once sanitized; a running recording follows at once. */
    void setScenes(String document);
    /** Stores where to stream. A null [key] keeps the one saved; it can never be read back. */
    void setStreamTarget(String url, @nullable String key, int kbps, int shortSide, int fps);
    /** Stores how the controller looks: org.yasvara.rekam.core.InterfaceSettings, packed. */
    void setInterface(int packed);
}
