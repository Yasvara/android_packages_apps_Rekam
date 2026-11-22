/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam;

import org.yasvara.rekam.AudioSource;
import org.yasvara.rekam.RecordRequest;

/** Engine state; sent on every change and once a second while recording. */
parcelable RekamState {
    const int IDLE = 0;
    const int STARTING = 1;
    const int RECORDING = 2;
    const int STOPPING = 3;

    const int STREAM_OFF = 0;
    const int STREAM_CONNECTING = 1;
    const int STREAM_LIVE = 2;
    const int STREAM_RECONNECTING = 3;
    const int STREAM_FAILED = 4;

    int phase = IDLE;
    /**
     * elapsedRealtime base of the recorded time: while running, recorded = now - sinceMs (pauses
     * move it forward). 0 when idle.
     */
    long sinceMs;
    boolean paused;
    /** Recorded time, pauses excluded, as of this state. */
    long recordedMs;
    long bytes;
    long durationUs;
    long dropped;
    /** Package being recorded, null for the entire screen. */
    @nullable String target;
    /** Last saved or recovered recording. */
    @nullable String lastUri;
    @nullable String error;
    /** The audio graph's strips; empty while it isn't running. */
    AudioSource[] sources;
    /** The settings Start and the tile use next. */
    @nullable RecordRequest last;
    /** Task being recorded, -1 for the entire screen. */
    int taskId = -1;
    /** What [last] resolves to on this device, for display. */
    @nullable String planSummary;
    /** What [last] writes, for an estimate of the time left. */
    long planBytesPerSecond;
    /** Changes with the scene collection: read it again with getScenes(). */
    int sceneRevision;
    /** The scene on air, or the one a recording starts on. */
    @nullable String liveScene;
    int streamPhase = STREAM_OFF;
    int streamKbps;
    long streamDropped;
    @nullable String streamError;
    /** The saved target; the key itself never leaves the engine. */
    @nullable String streamUrl;
    boolean streamKeySet;
    int streamTargetKbps;
    int streamShortSide;
    int streamFps;
    /** org.yasvara.rekam.core.InterfaceSettings, packed. */
    int interfaceSettings;
    /** The output of the recording under way; 0 otherwise. */
    int planWidth;
    int planHeight;
}
