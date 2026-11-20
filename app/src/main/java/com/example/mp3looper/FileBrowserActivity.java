package com.example.mp3looper;

import android.app.Activity;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Plain file-system picker for the MP3 (no MediaStore dependency, so it also finds files
 * on cards that the media scanner never indexed).
 *
 * <p>Listing runs on a worker thread: {@code File.listFiles()} on a cold or slow card -
 * and {@code File.exists()} on a dead mount point - used to block the UI thread long
 * enough for the system to report the app as not responding, which is what looked like
 * "the app does not open". Only folders and {@code .mp3} files are offered, because
 * anything else could never be looped.</p>
 */
public class FileBrowserActivity extends Activity {
    public static final String EXTRA_SELECTED_PATH = "selected_path";

    private TextView currentPathView;
    private ArrayAdapter<String> adapter;
    private final List<File> currentEntries = new ArrayList<File>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private HandlerThread workerThread;
    private Handler worker;
    /** Identifies the newest request so results for a folder the user left are dropped. */
    private int generation;

    private File currentDirectory;
    private boolean showingRoots;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_file_browser);

        currentPathView = (TextView) findViewById(R.id.current_path);
        ListView listView = (ListView) findViewById(R.id.file_list);
        Button upButton = (Button) findViewById(R.id.up_button);

        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, new ArrayList<String>());
        listView.setAdapter(adapter);

        workerThread = new HandlerThread("mp3-looper-browser");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());

        upButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (showingRoots) {
                    return;
                }
                if (currentDirectory != null && currentDirectory.getParentFile() != null) {
                    loadDirectory(currentDirectory.getParentFile());
                } else {
                    loadRoots();
                }
            }
        });

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> adapterView, View view, int position, long itemId) {
                if (position >= currentEntries.size()) {
                    return;
                }
                File selected = currentEntries.get(position);
                if (selected.isDirectory()) {
                    loadDirectory(selected);
                    return;
                }

                Intent data = new Intent();
                data.putExtra(EXTRA_SELECTED_PATH, selected.getAbsolutePath());
                setResult(RESULT_OK, data);
                finish();
            }
        });

        loadRoots();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (worker != null) {
            worker.removeCallbacksAndMessages(null);
        }
        if (workerThread != null) {
            workerThread.quit();
        }
        super.onDestroy();
    }

    private void loadRoots() {
        showingRoots = true;
        currentDirectory = null;
        currentPathView.setText(getString(R.string.storage_roots_label));
        load(null);
    }

    private void loadDirectory(File directory) {
        showingRoots = false;
        currentDirectory = directory;
        String path = directory.getAbsolutePath();
        currentPathView.setText(TextUtils.isEmpty(path) ? "/" : path);
        load(directory);
    }

    /** Reads the file system off the UI thread and applies the result if still relevant. */
    private void load(final File directory) {
        final int request = ++generation;
        currentEntries.clear();
        adapter.clear();
        adapter.add(getString(R.string.loading_folder));
        adapter.notifyDataSetChanged();

        worker.post(new Runnable() {
            @Override
            public void run() {
                final Listing listing = directory == null ? collectRoots() : listFolder(directory);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (request != generation || isFinishing()) {
                            return;
                        }
                        applyListing(listing);
                    }
                });
            }
        });
    }

    private void applyListing(Listing listing) {
        if (listing.failed) {
            Toast.makeText(this, R.string.error_open_folder, Toast.LENGTH_SHORT).show();
        }

        currentEntries.clear();
        currentEntries.addAll(listing.entries);

        List<String> labels = new ArrayList<String>();
        for (File file : listing.entries) {
            if (showingRoots) {
                labels.add("[STORAGE] " + file.getAbsolutePath());
            } else if (file.isDirectory()) {
                labels.add("[DIR] " + file.getName());
            } else {
                labels.add("[MP3] " + file.getName());
            }
        }
        if (labels.isEmpty()) {
            if (showingRoots) {
                // Nothing readable yet: no card inserted, or storage permission refused.
                Toast.makeText(this, R.string.error_storage_unavailable, Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            labels.add(getString(R.string.empty_folder));
        }

        adapter.clear();
        adapter.addAll(labels);
        adapter.notifyDataSetChanged();
    }

    /**
     * SdCardPath: the literal spellings are the point - cheap Android 4 ROMs mounted the
     * card under several of these names, and only one of them may be readable.
     */
    @SuppressLint("SdCardPath")
    private static Listing collectRoots() {
        // Paths spelled differently per vendor ROM of this generation; the first readable
        // one is usually the card the MP3 actually lives on.
        List<File> candidates = new ArrayList<File>();
        candidates.add(Environment.getExternalStorageDirectory());
        candidates.add(new File("/sdcard"));
        candidates.add(new File("/mnt/sdcard"));
        candidates.add(new File("/storage/emulated/0"));
        candidates.add(new File("/storage/sdcard0"));
        candidates.add(new File("/storage/sdcard1"));
        candidates.add(new File("/storage/extSdCard"));
        candidates.add(new File("/mnt/extSdCard"));
        candidates.add(new File("/mnt/ext_sd"));
        candidates.add(new File("/storage/ext_sd"));
        candidates.add(new File("/storage"));
        candidates.add(new File("/mnt"));

        Set<String> seenPaths = new LinkedHashSet<String>();
        List<File> roots = new ArrayList<File>();
        for (File candidate : candidates) {
            if (isReadableDirectory(candidate) && seenPaths.add(candidate.getAbsolutePath())) {
                roots.add(candidate);
            }
        }
        return new Listing(roots, false);
    }

    private static Listing listFolder(File directory) {
        File[] listedFiles = directory.listFiles();
        if (listedFiles == null) {
            return new Listing(new ArrayList<File>(), true);
        }

        List<File> entries = new ArrayList<File>();
        for (File file : listedFiles) {
            if (file == null) {
                continue;
            }
            if (file.isDirectory() || isMp3File(file)) {
                entries.add(file);
            }
        }

        Collections.sort(entries, new Comparator<File>() {
            @Override
            public int compare(File left, File right) {
                if (left.isDirectory() && !right.isDirectory()) {
                    return -1;
                }
                if (!left.isDirectory() && right.isDirectory()) {
                    return 1;
                }
                return left.getName().compareToIgnoreCase(right.getName());
            }
        });
        return new Listing(entries, false);
    }

    private static boolean isReadableDirectory(File file) {
        return file != null && file.isDirectory() && file.canRead();
    }

    private static boolean isMp3File(File file) {
        if (file.isDirectory()) {
            return false;
        }

        String normalizedName = file.getName().trim().toLowerCase(Locale.US);
        while (normalizedName.endsWith(".") || normalizedName.endsWith(" ")) {
            normalizedName = normalizedName.substring(0, normalizedName.length() - 1).trim();
        }
        return normalizedName.endsWith(".mp3");
    }

    /** Result of one background read, built off the UI thread and only rendered on it. */
    private static class Listing {
        final List<File> entries;
        final boolean failed;

        Listing(List<File> entries, boolean failed) {
            this.entries = entries == null ? new ArrayList<File>() : entries;
            this.failed = failed;
        }
    }
}
