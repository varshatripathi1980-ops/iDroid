// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.telecom.TelecomManager;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Minimal {@code ACTION_DIAL} handler required for {@code RoleManager.ROLE_DIALER} eligibility
 * when the user opts into setting iDroid as Android's default Phone app.
 */
public final class DialerActivity extends Activity {
    private EditText numberInput;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#111214"));
        int pad = dp(24);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("iDroid Phone");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        numberInput = new EditText(this);
        numberInput.setInputType(InputType.TYPE_CLASS_PHONE);
        numberInput.setHint("Phone number");
        numberInput.setHintTextColor(Color.parseColor("#888888"));
        numberInput.setTextColor(Color.WHITE);
        numberInput.setTextSize(20);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(20);
        root.addView(numberInput, lp);

        applyIntent(getIntent());

        Button callBtn = new Button(this);
        callBtn.setText("Call");
        callBtn.setOnClickListener(v -> placeCall());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(16);
        root.addView(callBtn, btnLp);

        Button openIos = new Button(this);
        openIos.setText("Open iDroid");
        openIos.setOnClickListener(v -> {
            startActivity(new Intent(this, MainActivity.class));
            finish();
        });
        root.addView(openIos, btnLp);

        Button defaultApps = new Button(this);
        defaultApps.setText("Default Phone app settings");
        defaultApps.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
            } catch (RuntimeException ignored) {
            }
        });
        root.addView(defaultApps, btnLp);

        setContentView(root);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntent(intent);
    }

    private void applyIntent(Intent intent) {
        if (intent == null || numberInput == null) return;
        Uri data = intent.getData();
        if (data != null && "tel".equals(data.getScheme()) && data.getSchemeSpecificPart() != null) {
            numberInput.setText(data.getSchemeSpecificPart());
        }
    }

    private void placeCall() {
        String num = numberInput.getText().toString().trim();
        if (num.isEmpty()) return;
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Grant Phone permission in iDroid Settings first.", Toast.LENGTH_SHORT).show();
            return;
        }
        TelecomManager tm = getSystemService(TelecomManager.class);
        if (tm == null) return;
        try {
            tm.placeCall(Uri.fromParts("tel", num, null), new Bundle());
            finish();
        } catch (RuntimeException e) {
            Toast.makeText(this, "Unable to place call.", Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
