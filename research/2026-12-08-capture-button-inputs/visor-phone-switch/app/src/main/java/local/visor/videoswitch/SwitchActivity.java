package local.visor.videoswitch;

import android.Manifest;
import android.app.Activity;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class SwitchActivity extends Activity {
    private static final int ACCESS = 1;
    private SharedPreferences preferences;
    private EditText token;
    private Spinner feedback;
    private TextView status;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        if ("status".equals(key)) showStatus();
    };

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("video_switch", MODE_PRIVATE);
    }

    @Override public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        preferences = preferences(this);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(pad, pad, pad, pad);
        column.setLayoutParams(new ScrollView.LayoutParams(-1, -2));
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(column);
        setContentView(scroll);

        status = new TextView(this);
        status.setTextSize(18);
        status.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(status);
        Button switchNow = new Button(this);
        switchNow.setText("Switch profile now");
        switchNow.setOnClickListener(view -> {
            if (preferences.getBoolean("enabled", false)) {
                startForegroundService(SwitchService.switchIntent(this));
            } else {
                showToast("Start the switch service first.");
            }
        });
        column.addView(switchNow);
        if (Build.VERSION.SDK_INT >= 33) {
            Button addTile = new Button(this);
            addTile.setText("Add Quick Settings tile");
            addTile.setOnClickListener(view -> requestTile());
            column.addView(addTile);
        }
        CheckBox wake = new CheckBox(this);
        wake.setText("Switch when the assistant wakes");
        wake.setChecked(preferences.getBoolean("assistant_trigger", true));
        wake.setOnCheckedChangeListener((view, checked) -> preferences.edit().putBoolean("assistant_trigger", checked).apply());
        column.addView(wake);
        TextView instructions = new TextView(this);
        instructions.setText("In Visor → Settings → Apps → Programs and agents, add a program with Status, Settings, and Raw protocol. Keep Developer mode on for the assistant trigger.");
        instructions.setPadding(0, pad / 2, 0, pad / 2);
        column.addView(instructions);

        token = new EditText(this);
        token.setHint(preferences.contains("token") ? "Program token saved" : "Visor program token");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setSingleLine(true);
        column.addView(token, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView feedbackLabel = new TextView(this);
        feedbackLabel.setText("Profile switch feedback");
        feedbackLabel.setPadding(0, pad / 2, 0, 0);
        column.addView(feedbackLabel);
        feedback = new Spinner(this);
        feedback.setContentDescription("Profile switch feedback");
        ArrayAdapter<String> choices = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"Quiet", "Phone vibration", "Phone tone", "Glasses tone (Bluetooth audio)"});
        choices.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        feedback.setAdapter(choices);
        feedback.setSelection(preferences.getInt("feedback", 0));
        feedback.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, android.view.View view, int selected, long id) {
                preferences.edit().putInt("feedback", selected).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        column.addView(feedback);

        Button start = new Button(this);
        start.setText("Start and resume after reboot");
        start.setOnClickListener(view -> requestStart());
        column.addView(start);
        Button stop = new Button(this);
        stop.setText("Stop");
        stop.setOnClickListener(view -> {
            preferences.edit().putBoolean("enabled", false).putString("status", "Stopped").apply();
            stopService(new Intent(this, SwitchService.class));
        });
        column.addView(stop);
        showStatus();
    }

    @Override protected void onStart() {
        super.onStart();
        preferences.registerOnSharedPreferenceChangeListener(listener);
        showStatus();
    }

    @Override protected void onStop() {
        preferences.unregisterOnSharedPreferenceChangeListener(listener);
        super.onStop();
    }

    private void showStatus() {
        status.setText(preferences.getString("status", "Stopped"));
    }

    private void requestTile() {
        getSystemService(StatusBarManager.class).requestAddTileService(
                new ComponentName(this, ProfileTile.class), "Video Profile",
                Icon.createWithResource(this, android.R.drawable.ic_menu_camera),
                getMainExecutor(), result -> {
                    if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                            || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                        showToast("Video Profile is in Quick Settings.");
                    }
                });
    }

    private void showToast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private void requestStart() {
        String entered = token.getText().toString().trim();
        String saved = entered.isEmpty() ? preferences.getString("token", "") : entered;
        if (!saved.matches("[A-Za-z0-9_-]{32}")) {
            token.setError("Enter the program token from Add a program in Visor.");
            return;
        }
        preferences.edit().putString("token", saved).putInt("feedback", feedback.getSelectedItemPosition()).apply();
        token.setText("");
        token.setHint("Program token saved");
        List<String> permissions = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!permissions.isEmpty()) {
            requestPermissions(permissions.toArray(new String[0]), ACCESS);
        } else {
            startSwitch();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == ACCESS) startSwitch();
    }

    private void startSwitch() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            status.setText("Nearby devices permission is required for the connected-device service.");
            return;
        }
        preferences.edit().putBoolean("enabled", true).apply();
        startForegroundService(new Intent(this, SwitchService.class));
    }
}
