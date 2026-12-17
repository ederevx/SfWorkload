/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.sfworkload;

import android.content.Context;
import android.os.Bundle;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * In-memory, capacity-bounded evidence for the hwui/app/game modes.
 *
 * <p>Rows are buffered while the repetition runs and written only after the measured interval has
 * ended. The buffers are synchronized because frame callbacks, the View draw callback, the frame
 * metrics listener and the instrumentation snapshot can observe them from different threads. Nothing
 * reaches the filesystem on a frame callback path.
 */
final class ModeEvidence {

    static final String MODE_HEADER = "row_type,sequence,frame_index,phase,measured,mode,"
            + "callback_ns,uptime_ns,frame_time_ns,vsync_id,deadline_ns,expected_ns,late,"
            + "invalidation_ns,draw_start_ns,draw_end_ns,rendered_sequence,rendered_checksum,"
            + "work_units,target_ns,actual_work_ns,session_report_sequence,session_report_ok,"
            + "session_report_error,worker_tids,completed_work_units,result_checksum,"
            + "metric_delivery_ns,metric_drop_count,metric_total_duration_ns,metric_layout_ns,"
            + "metric_draw_ns,metric_sync_ns,metric_command_issue_ns,metric_swap_ns,"
            + "metric_gpu_ns,metric_intended_vsync_ns,metric_vsync_ns,metric_deadline_ns,"
            + "metric_first_draw,metric_association,error";

    static final String SESSION_HEADER = "sequence,frame_index,phase,worker_tids,"
            + "target_duration_ns,preferred_update_rate_ns,work_units,worker_count,"
            + "worker_start_ns,worker_end_ns,worker_durations_ns,cycle_start_ns,cycle_end_ns,"
            + "actual_duration_ns,report_attempted,report_sequence,report_start_ns,report_end_ns,"
            + "report_ok,report_error,completed_work_units,result_checksum,error";

    static final String RENDER_HEADER = "sequence,phase,measured,payload,producer_tid,"
            + "surface_generation,render_start_ns,geometry_end_ns,draw_end_ns,swap_start_ns,"
            + "swap_end_ns,draw_calls,passes,completed_instances,checksum,success,error";

    private final int maxRows;
    private final List<String> modeRows = new ArrayList<>();
    private final List<String> sessionRows = new ArrayList<>();
    private final List<String> renderRows = new ArrayList<>();
    private final Bundle summary = new Bundle();
    private boolean overflow;
    private boolean emitted;

    ModeEvidence(int maxRows) {
        this.maxRows = Math.max(64, maxRows);
    }

    synchronized void addModeRow(String row) {
        if (emitted) {
            return;
        }
        if (modeRows.size() >= maxRows) {
            overflow = true;
            return;
        }
        modeRows.add(row);
    }

    synchronized void addSessionRow(String row) {
        if (emitted) {
            return;
        }
        if (sessionRows.size() >= maxRows) {
            overflow = true;
            return;
        }
        sessionRows.add(row);
    }

    synchronized void addRenderRow(String row) {
        if (emitted) {
            return;
        }
        if (renderRows.size() >= maxRows) {
            overflow = true;
            return;
        }
        renderRows.add(row);
    }

    synchronized void putSummaryString(String key, String value) {
        summary.putString(key, value);
    }

    synchronized void putSummaryInt(String key, int value) {
        summary.putInt(key, value);
    }

    synchronized void putSummaryLong(String key, long value) {
        summary.putLong(key, value);
    }

    synchronized void putSummaryBoolean(String key, boolean value) {
        summary.putBoolean(key, value);
    }

    synchronized boolean isOverflowed() {
        return overflow;
    }

    synchronized int modeRowCount() {
        return modeRows.size();
    }

    synchronized int sessionRowCount() {
        return sessionRows.size();
    }

    synchronized int renderRowCount() {
        return renderRows.size();
    }

    synchronized Bundle summarySnapshot() {
        return new Bundle(summary);
    }

    /**
     * Writes the mode and explicit-session CSVs and records their identities in {@code status}.
     * Called on the evidence executor after the measured interval has ended.
     */
    synchronized Bundle emit(Context context, RunConfig config, int repetition, Bundle status) {
        emitted = true;
        String error = null;
        if (!RunConfig.MODE_SF.equals(config.mode())) {
            byte[] modeBytes = rowsBytes(MODE_HEADER, modeRows);
            String modeError = RunLedger.writeFile(context, status, "mode_file",
                    RunConfig.modeFileName(config.evidenceStem(), repetition), modeBytes,
                    config.maxInlineText());
            if (modeError != null) {
                error = modeError;
            }
        }
        if (RunConfig.MODE_APP.equals(config.mode()) || RunConfig.MODE_GAME.equals(config.mode())) {
            byte[] sessionBytes = rowsBytes(SESSION_HEADER, sessionRows);
            String sessionError = RunLedger.writeFile(context, status, "session_file",
                    RunConfig.sessionFileName(config.evidenceStem(), repetition), sessionBytes,
                    config.maxInlineText());
            if (sessionError != null) {
                error = error == null ? sessionError : error + "; " + sessionError;
            }
        }
        if (config.requiresRenderEvidence()) {
            byte[] renderBytes = rowsBytes(RENDER_HEADER, renderRows);
            String renderError = RunLedger.writeFile(context, status, "render_file",
                    RunConfig.renderFileName(config.evidenceStem(), repetition), renderBytes,
                    config.maxInlineText());
            if (renderError != null) {
                error = error == null ? renderError : error + "; " + renderError;
            }
        }
        if (overflow) {
            String overflowError = "mode evidence row capacity " + maxRows + " exceeded";
            error = error == null ? overflowError : error + "; " + overflowError;
        }
        if (error != null) {
            String bounded = RunConfig.bounded(error, config.maxInlineText());
            status.putBoolean("evidence_missing", true);
            String previous = status.getString("evidence_error");
            status.putString("evidence_error", previous == null || previous.isEmpty()
                    ? bounded : RunConfig.bounded(previous + "; " + bounded,
                            config.maxInlineText()));
        }
        return status;
    }

    private static byte[] rowsBytes(String header, List<String> rows) {
        StringBuilder sb = new StringBuilder((rows.size() + 1) * 96);
        sb.append(header).append('\n');
        for (String row : rows) {
            sb.append(row).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String safe(String value) {
        if (value == null) {
            return "";
        }
        return value.replace(',', ';').replace('\n', ' ').replace('\r', ' ');
    }
}
