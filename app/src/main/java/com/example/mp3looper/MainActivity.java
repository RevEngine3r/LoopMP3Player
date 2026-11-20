package com.example.mp3looper;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * Picks the MP3 and shows what the loop is doing.
 *
 * <p>Opening the app is also a self-heal action: it always asks
 * {@link PlaybackService} to verify (and restart if needed) the loop, which is why a
 * device that "opened but stayed silent" recovers as soon as the icon is tapped.</p>
 */
public class MainActivity extends Activity {
    private static final int REQUEST_PICK_MP3 = 1001;
    private static final int REQUEST_STORAGE_PERMISSION = 1002;
    private static final long STATUS_REFRESH_MS = 1_000L;

    private TextView selectedPathView;
    private TextView statusView;
    private Button controlButton;
    private Button batteryButton;

    private final Handler statusHandler = new Handler(Looper.getMainLooper());
    private final Runnable statusUpdater = new Runnable() {
        @Override
        public void run() {
            refreshState();
            statusHandler.postDelayed(this, STATUS_REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        selectedPathView = (TextView) findViewById(R.id.selected_path);
        statusView = (TextView) findViewById(R.id.status_text);
        controlButton = (Button) findViewById(R.id.control_button);
        batteryButton = (Button) findViewById(R.id.battery_button);
        Button browseButton = (Button) findViewById(R.id.browse_button);
        Button enterPathButton = (Button) findViewById(R.id.enter_path_button);

        browseButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Intent intent = new Intent(MainActivity.this, FileBrowserActivity.class);
                startActivityForResult(intent, REQUEST_PICK_MP3);
            }
        });

        enterPathButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showManualPathDialog();
            }
        });

        controlButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                togglePlayback();
            }
        });

        batteryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                BatteryExclusions.openSettings(MainActivity.this);
            }
        });

        requestStoragePermissionIfNeeded();
        refreshState();
        ensurePlayback();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Opening the app is enough to bring the loop back if anything killed it.
        ensurePlayback();
        statusHandler.postDelayed(statusUpdater, STATUS_REFRESH_MS);
        refreshState();
    }

    @Override
    protected void onPause() {
        statusHandler.removeCallbacks(statusUpdater);
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_STORAGE_PERMISSION) {
            // The answer decides whether the saved path is readable at all.
            ensurePlayback();
            refreshState();
            return;
        }
        if (requestCode != REQUEST_PICK_MP3 || resultCode != RESULT_OK || data == null) {
            return;
        }

        String selectedPath = data.getStringExtra(FileBrowserActivity.EXTRA_SELECTED_PATH);
        if (TextUtils.isEmpty(selectedPath)) {
            Toast.makeText(this, R.string.error_no_file_selected, Toast.LENGTH_SHORT).show();
            return;
        }

        File file = new File(selectedPath);
        if (!file.isFile()) {
            Toast.makeText(this, R.string.error_file_missing, Toast.LENGTH_SHORT).show();
            return;
        }

        savePathAndStart(file.getAbsolutePath());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        ensurePlayback();
    }

    private void togglePlayback() {
        if (PlaybackService.isPlaying()) {
            PlaybackService.stop(this);
            Toast.makeText(this, R.string.status_stopped, Toast.LENGTH_SHORT).show();
            refreshState();
            return;
        }

        String path = Prefs.loadMp3Path(this);
        if (TextUtils.isEmpty(path)) {
            Toast.makeText(this, R.string.error_no_file_selected, Toast.LENGTH_SHORT).show();
            return;
        }

        Prefs.setUserStopped(this, false);
        PlaybackService.start(this, true);
        refreshState();
    }

    /** Asks the service to check the loop; a running loop is left untouched (no gap). */
    private void ensurePlayback() {
        if (Prefs.isUserStopped(this)) {
            return;
        }
        if (TextUtils.isEmpty(Prefs.loadMp3Path(this))) {
            return;
        }
        PlaybackService.start(this);
    }

    private void refreshState() {
        String path = Prefs.loadMp3Path(this);
        boolean playing = PlaybackService.isPlaying();

        batteryButton.setVisibility(BatteryExclusions.shouldPrompt(this) ? View.VISIBLE : View.GONE);
        selectedPathView.setText(TextUtils.isEmpty(path)
                ? getString(R.string.no_file_selected)
                : path);

        if (TextUtils.isEmpty(path)) {
            statusView.setText(R.string.status_idle);
        } else if (!new File(path).isFile()) {
            statusView.setText(R.string.error_file_missing);
        } else if (playing) {
            statusView.setText(R.string.status_playing);
        } else if (Prefs.isUserStopped(this)) {
            statusView.setText(R.string.status_stopped);
        } else {
            String lastError = PlaybackService.getLastError();
            statusView.setText(TextUtils.isEmpty(lastError)
                    ? getString(R.string.status_starting)
                    : lastError);
        }

        controlButton.setText(playing ? R.string.control_stop : R.string.control_start);
    }

    private void showManualPathDialog() {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(getString(R.string.manual_path_hint));

        String currentPath = Prefs.loadMp3Path(this);
        if (!TextUtils.isEmpty(currentPath)) {
            input.setText(currentPath);
            input.setSelection(currentPath.length());
        }

        new AlertDialog.Builder(this)
                .setTitle(R.string.enter_path_button)
                .setView(input)
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int which) {
                        String enteredPath = input.getText().toString().trim();
                        if (TextUtils.isEmpty(enteredPath)) {
                            Toast.makeText(MainActivity.this, R.string.error_no_file_selected, Toast.LENGTH_SHORT).show();
                            return;
                        }

                        File file = new File(enteredPath);
                        if (!file.isFile()) {
                            Toast.makeText(MainActivity.this, R.string.error_file_missing, Toast.LENGTH_SHORT).show();
                            return;
                        }

                        savePathAndStart(file.getAbsolutePath());
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void savePathAndStart(String absolutePath) {
        Prefs.saveMp3Path(this, absolutePath);
        // Force restart: a new file must replace the currently looping one immediately.
        PlaybackService.start(this, true);
        refreshState();
        Toast.makeText(this, R.string.saved_and_started, Toast.LENGTH_SHORT).show();
    }

    /**
     * Android 4 (the primary target) grants storage at install time. On 6.0+ the same
     * APK has to ask, otherwise every path check fails and nothing plays; on 13+ the
     * storage permission was replaced by the granular media permissions.
     */
    private void requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || hasStoragePermission()) {
            return;
        }
        try {
            requestPermissions(storagePermissions(), REQUEST_STORAGE_PERMISSION);
        } catch (Exception exception) {
            Toast.makeText(this, R.string.error_permission_needed, Toast.LENGTH_LONG).show();
        }
    }

    /** InlinedApi: these names are only handed to the runtime on Android 6+ devices. */
    @SuppressLint("InlinedApi")
    private String[] storagePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return new String[]{Manifest.permission.READ_MEDIA_AUDIO};
        }
        return new String[]{
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE};
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        for (String permission : storagePermissions()) {
            try {
                if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    return false;
                }
            } catch (Exception exception) {
                return false;
            }
        }
        return true;
    }
}
