// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.telecom.Call;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Fallback in-call UI shown only for incoming or non-iDroid calls while iDroid is set as
 * Android's default Phone app ({@link IdroidInCallService}). Outgoing calls placed from iOS
 * Phone keep the user inside iOS instead.
 */
public final class InCallActivity extends Activity implements IdroidInCallService.ExternalListener {
    private TextView stateView;
    private TextView numberView;
    private Button answerBtn;
    private Button muteBtn;
    private Button speakerBtn;
    private Button endBtn;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#0D0F12"));
        int pad = dp(24);
        root.setPadding(pad, pad, pad, pad);

        stateView = new TextView(this);
        stateView.setTextColor(Color.parseColor("#9BA3AE"));
        stateView.setTextSize(16);
        stateView.setGravity(Gravity.CENTER);
        root.addView(stateView);

        numberView = new TextView(this);
        numberView.setTextColor(Color.WHITE);
        numberView.setTextSize(28);
        numberView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        root.addView(numberView, lp);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ctrlLp.topMargin = dp(32);

        answerBtn = new Button(this);
        answerBtn.setText("Answer");
        answerBtn.setOnClickListener(v -> IdroidInCallService.answerExternal());
        controls.addView(answerBtn);

        muteBtn = new Button(this);
        muteBtn.setText("Mute");
        muteBtn.setOnClickListener(v -> {
            boolean next = !IdroidInCallService.isMutedState();
            IdroidInCallService.setMutedExternal(next);
            refresh();
        });
        controls.addView(muteBtn);

        speakerBtn = new Button(this);
        speakerBtn.setText("Speaker");
        speakerBtn.setOnClickListener(v -> {
            boolean next = !IdroidInCallService.isSpeakerState();
            IdroidInCallService.setSpeakerExternal(next);
            refresh();
        });
        controls.addView(speakerBtn);

        endBtn = new Button(this);
        endBtn.setText("End call");
        endBtn.setOnClickListener(v -> IdroidInCallService.hangupExternal());
        controls.addView(endBtn);

        root.addView(controls, ctrlLp);
        setContentView(root);
    }

    @Override
    protected void onStart() {
        super.onStart();
        IdroidInCallService.addExternalListener(this);
        refresh();
    }

    @Override
    protected void onStop() {
        IdroidInCallService.removeExternalListener(this);
        super.onStop();
    }

    @Override
    public void onExternalCallChanged(Call call) {
        runOnUiThread(this::refresh);
    }

    private void refresh() {
        Call call = IdroidInCallService.getExternalCall();
        if (call == null) {
            finish();
            return;
        }
        int state = call.getState();
        stateView.setText(IdroidInCallService.stateLabel(state));
        String num = IdroidInCallService.handleNumber(call);
        numberView.setText(num.isEmpty() ? "Unknown caller" : num);
        boolean ringing = state == Call.STATE_RINGING;
        answerBtn.setVisibility(ringing ? View.VISIBLE : View.GONE);
        muteBtn.setVisibility(ringing ? View.GONE : View.VISIBLE);
        speakerBtn.setVisibility(ringing ? View.GONE : View.VISIBLE);
        muteBtn.setText(IdroidInCallService.isMutedState() ? "Unmute" : "Mute");
        speakerBtn.setText(IdroidInCallService.isSpeakerState() ? "Speaker: On" : "Speaker: Off");
        endBtn.setText(ringing ? "Decline" : "End call");
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
