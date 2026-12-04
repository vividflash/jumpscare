/*
 * Copyright (c) 2026, vividflash
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package com.vividflash.jumpscare;

import com.google.inject.Provides;
import com.vividflash.jumpscare.JumpscareConfig.SoundSource;
import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Random;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import javax.inject.Inject;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.CommandExecuted;
import net.runelite.api.events.GameTick;
import net.runelite.client.audio.AudioPlayer;
import net.runelite.client.chat.ChatMessageBuilder;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.Filepath;

@Slf4j
@PluginDescriptor(
    name = "Jumpscare",
    description = "Rare Full-Screen Image and Scream Sound",
    tags = {"jumpscare", "scare", "prank", "fun"},
    internalName = "jumpscare",
    legacyDataDirectory = "jumpscare"
)
public class JumpscarePlugin extends Plugin
{
    // All file I/O stays inside this plugin's data folder. Created on startup so users can drop
    // their custom image or WAV into it. Null when it could not be set up.
    private volatile Filepath pluginDir;

    private static final String CONFIG_GROUP = "jumpscare";
    private static final String FLASH_MODE_KEY = "flashMode";
    private static final String LAST_SEEN_VERSION_KEY = "lastSeenVersion";

    // The release the one-time notice below belongs to, not the packaged version.
    private static final String VERSION = "1.9";
    private static final String UPDATE_MESSAGE =
        "Jumpscare v" + VERSION
            + ": Restored Old Default Sound, New One Is Now Named Stinger.";

    // Dark red for the one-time update notice, legible on either chatbox background.
    private static final Color UPDATE_MESSAGE_COLOR = new Color(0x8B0000);
    private static final String CUSTOM_IMAGE_KEY = "customImagePath";
    private static final String CUSTOM_SOUND_KEY = "customSoundPath";
    private static final String CHANCE_KEY = "chanceDenominator";
    private static final String DURATION_KEY = "durationMs";
    private static final String TEST_MODE_KEY = "testMode";

    // Overrides the chance read at trigger time while Test Mode is on. Nothing is written to the
    // profile, so no stash or restore is needed.
    private static final int TEST_MODE_CHANCE = 10;

    // Largest custom sound file read into memory. A 16-bit stereo 44.1 kHz WAV runs about 176 KB a
    // second, so this allows roughly 30 seconds, far past the longest scare, while a large file
    // named by mistake cannot fill the heap.
    private static final long MAX_CUSTOM_SOUND_BYTES = 5L * 1024 * 1024;

    // Chance defaults shipped by earlier releases. RuneLite writes every config default into the
    // profile at first load, so raising the default later never reaches an existing install; a
    // value equal to one of these is indistinguishable from an inherited default and gets cleared
    // once, anything else is a deliberate choice and left alone.
    private static final int[] STALE_CHANCE_DEFAULTS = {100_000, 10_000};

    // Hidden flag recording that the one-time migration ran, so it never overrides a choice the
    // user makes later.
    private static final String MIGRATION_KEY = "migratedV15";

    // Hard ceiling on the scare duration, enforced in code as well as via @Range so a stale
    // out-of-range config value can never leave a full-screen overlay covering the client
    // indefinitely.
    private static final int MAX_DURATION_MS = 10_000;

    // Hidden flag (never shown in the config panel) recording that the user accepted the epilepsy
    // warning once, so startup doesn't re-prompt.
    private static final String FLASH_ACK_KEY = "flashWarningAcknowledged";

    private final Random random = new Random();

    @Inject
    private Client client;

    @Inject
    private JumpscareConfig config;

    @Inject
    private JumpscareOverlay overlay;

    @Inject
    private OverlayManager overlayManager;

    @Inject
    private AudioPlayer audioPlayer;

    @Inject
    private ConfigManager configManager;

    @Inject
    private ScheduledExecutorService executor;

    @Inject
    private ChatMessageManager chatMessageManager;

    // One update check per session; reset on startUp.
    private boolean updateChecked;

    // System.nanoTime() at which the current scare stops being drawn; 0 when no scare has been
    // armed. A primitive so the per-frame check allocates nothing.
    private volatile long scareDeadlineNanos;

    // System.nanoTime() when the current scare started, for the overlay's elapsed time (flash
    // colour, GIF frame). A primitive from the monotonic clock, so a scare frame allocates nothing
    // and a wall-clock step cannot shift the animation.
    private volatile long scareStartNanos;

    // Whether the current scare draws flash colours instead of the image, fixed when the scare
    // fires. Flash mode only counts once the epilepsy warning was accepted: switching it on stores
    // the setting at once while the warning opens later on the Swing thread, so a scare in between
    // must not flash.
    private volatile boolean activeFlash;

    // True from showing the epilepsy warning until it is answered.
    private volatile boolean flashWarningPending;

    // The tick roll's denominator (Test Mode's fixed chance, or the configured chance), cached so
    // onGameTick reads no config. Written on startUp and ConfigChanged, read on the client thread.
    private volatile int rollDenominator = 1;

    // Animated custom images keep frames this large at most (longest side); the overlay upscales to
    // the canvas, and uncompressed frames at full screen resolution would multiply the heap cost
    // for little visible gain during a sub-second scare.
    private static final int MAX_ANIMATED_DIMENSION = 512;

    // Static custom images keep more detail than animated ones, since only one frame is held, but
    // still get a ceiling so a very large file cannot pin tens of megabytes for as long as the
    // plugin runs.
    private static final int MAX_STATIC_DIMENSION = 2048;

    // The image the overlay should draw for the current scare (bundled or custom).
    private volatile AnimatedImage activeImage;

    // The theme of the currently active scare (drives flash colours).
    private volatile JumpscareTheme activeTheme = JumpscareTheme.SCARY;

    // The bundled default images and sounds, loaded once at start-up so no trigger has to go back
    // to the jar for them.
    private AnimatedImage bundledScary;
    private AnimatedImage bundledHappy;
    private volatile byte[] bundledAlarmBytes;
    private volatile byte[] bundledStingerBytes;
    private volatile byte[] bundledHappyBytes;

    // The configured custom image and sound, preloaded on the executor at startup and whenever
    // their config keys change, so the trigger path never reads a file. Null when unset or
    // unloadable, in which case the trigger falls back to the bundled assets.
    private volatile AnimatedImage customImage;
    private volatile byte[] customSoundBytes;

    // Human-readable outcome of the last custom image/sound load attempt ("loaded", "file not found
    // in ...", ...), shown by plain ::stest so users can see why a custom file isn't used without
    // digging through client.log. Null when no file name is configured (or none loaded yet).
    private volatile String customImageStatus;
    private volatile String customSoundStatus;

    // lastModified/length fingerprint of the custom file at its last load attempt (-1 when the file
    // was missing). Each trigger re-stats the configured files on the executor and reloads on
    // mismatch, so late file drops and same-name replacements heal by the next scare without a
    // plugin toggle.
    private volatile long customImageStamp;
    private volatile long customSoundStamp;

    // Load generations: each (re)load bumps its counter and only the newest load may publish its
    // result, so a slow decode can't overwrite a newer config edit, and results arriving after
    // shutDown are dropped.
    private final AtomicInteger imageLoadGen = new AtomicInteger();
    private final AtomicInteger soundLoadGen = new AtomicInteger();

    // True between startUp and shutDown. A refresh queued by a scare can run after shutDown and
    // would take a load generation newer than its bump, so loads and refreshes also check this
    // before doing work or publishing.
    private volatile boolean running;

    @Override
    protected void startUp()
    {
        if (log.isDebugEnabled())
        {
            log.debug("[state] startUp");
        }
        running = true;
        if (log.isDebugEnabled())
        {
            log.debug("[config] chance=1/{} durationMs={} imageSource={} soundSource={} soundEnabled={} volume={} flashMode={} testMode={}",
                config.chanceDenominator(), config.durationMs(), config.imageSource(), config.soundSource(),
                config.soundEnabled(), config.volume(), config.flashMode(), config.testMode());
        }
        updateChecked = false;
        try
        {
            pluginDir = getPluginDirectory();
            pluginDir.createDirectories();
        }
        catch (IOException | RuntimeException e)
        {
            log.warn("Could not create plugin folder", e);
        }
        bundledScary = loadBundledImage("scare.png");
        bundledHappy = loadBundledImage("happy.png");
        bundledAlarmBytes = loadBundledBytes("alarm.wav");
        bundledStingerBytes = loadBundledBytes("stinger.wav");
        bundledHappyBytes = loadBundledBytes("happy.wav");
        migrateOnce();

        // Test Mode is momentary: never let it survive a restart, so a session
        // always begins on the user's real settings. There is nothing else to
        // undo, since the override only ever lived in the read path.
        if (config.testMode())
        {
            configManager.setConfiguration(CONFIG_GROUP, TEST_MODE_KEY, false);
        }
        updateRollDenominator();

        reloadCustomImage();
        reloadCustomSound();
        overlayManager.add(overlay);

        // Flash mode may have been switched on while the plugin was disabled
        // (a stopped plugin gets no ConfigChanged events), so the enable-time
        // warning can be bypassed. Catch up here unless already acknowledged.
        if (config.flashMode() && !Boolean.parseBoolean(
            configManager.getConfiguration(CONFIG_GROUP, FLASH_ACK_KEY)))
        {
            confirmFlashMode();
        }
    }

    @Override
    protected void shutDown()
    {
        if (log.isDebugEnabled())
        {
            log.debug("[state] shutDown");
        }
        running = false;
        overlayManager.remove(overlay);
        scareDeadlineNanos = 0;
        scareStartNanos = 0;
        activeFlash = false;
        activeImage = null;
        // Release all decoded frames so a disabled plugin pins no heap; the
        // generation bumps also invalidate any load still in flight.
        imageLoadGen.incrementAndGet();
        soundLoadGen.incrementAndGet();
        bundledScary = null;
        bundledHappy = null;
        bundledAlarmBytes = null;
        bundledStingerBytes = null;
        bundledHappyBytes = null;
        customImage = null;
        customSoundBytes = null;
        customImageStatus = null;
        customSoundStatus = null;
        customImageStamp = 0;
        customSoundStamp = 0;
    }

    // One-time repair of settings that earlier releases left in a state the user cannot have
    // intended, gated so it never overrides a later choice.
    private void migrateOnce()
    {
        if (Boolean.parseBoolean(configManager.getConfiguration(CONFIG_GROUP, MIGRATION_KEY)))
        {
            return;
        }
        if (log.isDebugEnabled())
        {
            log.debug("[migrate] running one-time migration");
        }
        configManager.setConfiguration(CONFIG_GROUP, MIGRATION_KEY, true);
        migrateStaleChanceDefault();
        migrateOversizeDuration();
    }

    // Clamp a stored duration above the cap back in range. Trigger time already clamps, so this
    // only aligns the panel value with it.
    private void migrateOversizeDuration()
    {
        if (config.durationMs() > MAX_DURATION_MS)
        {
            log.info("[migrate] duration {} clamped to {}", config.durationMs(), MAX_DURATION_MS);
            configManager.setConfiguration(CONFIG_GROUP, DURATION_KEY, MAX_DURATION_MS);
        }
    }

    // Move a chance still on an old default onto today's default. Unsetting alone isn't enough: the
    // config framework re-persists defaults at client start, before this runs, so an unset int
    // would render as the panel's range minimum (1) for the rest of the session; unset to read
    // today's default through the proxy, then write it back explicitly.
    private void migrateStaleChanceDefault()
    {
        int chance = config.chanceDenominator();
        for (int stale : STALE_CHANCE_DEFAULTS)
        {
            if (chance == stale)
            {
                log.info("[migrate] stale chance default 1/{} reset to current default", chance);
                configManager.unsetConfiguration(CONFIG_GROUP, CHANCE_KEY);
                configManager.setConfiguration(CONFIG_GROUP, CHANCE_KEY, config.chanceDenominator());
                return;
            }
        }
    }

    @Provides
    JumpscareConfig provideConfig(ConfigManager configManager)
    {
        return configManager.getConfig(JumpscareConfig.class);
    }

    // One-time post-update notice: on the first logged-in tick after the plugin version changes,
    // summarise the update in chat. The version is recorded immediately, so it prints once after an
    // update and not on later restarts or plugin toggles. Fresh installs (and updates from versions
    // predating this notice) record the version silently.
    private void maybeAnnounceUpdate()
    {
        if (updateChecked)
        {
            return;
        }
        updateChecked = true;

        String lastSeen = configManager.getConfiguration(CONFIG_GROUP, LAST_SEEN_VERSION_KEY);
        if (VERSION.equals(lastSeen))
        {
            return;
        }
        configManager.setConfiguration(CONFIG_GROUP, LAST_SEEN_VERSION_KEY, VERSION);
        if (lastSeen == null || lastSeen.isEmpty())
        {
            if (log.isDebugEnabled())
            {
                log.debug("[update] first run on version {}, notice skipped", VERSION);
            }
            return;
        }
        if (log.isDebugEnabled())
        {
            log.debug("[update] version changed {} -> {}, notice sent", lastSeen, VERSION);
        }

        chatMessageManager.queue(QueuedMessage.builder()
            .type(ChatMessageType.CONSOLE)
            .runeLiteFormattedMessage(new ChatMessageBuilder()
                .append(UPDATE_MESSAGE_COLOR, UPDATE_MESSAGE)
                .build())
            .build());
    }

    // Confirm enabling flash mode with an epilepsy warning, reverting the toggle if declined. Done
    // here rather than via the ConfigItem warning attribute, which fires on every change: disabling
    // flash again must not prompt.
    @Subscribe
    public void onConfigChanged(ConfigChanged event)
    {
        if (!CONFIG_GROUP.equals(event.getGroup()))
        {
            return;
        }

        if (log.isDebugEnabled())
        {
            log.debug("[config] changed {}={}", event.getKey(), event.getNewValue());
        }
        if (FLASH_MODE_KEY.equals(event.getKey()) && Boolean.parseBoolean(event.getNewValue()))
        {
            confirmFlashMode();
        }
        else if (CUSTOM_IMAGE_KEY.equals(event.getKey()))
        {
            reloadCustomImage();
        }
        else if (CUSTOM_SOUND_KEY.equals(event.getKey()))
        {
            reloadCustomSound();
        }
        else if (CHANCE_KEY.equals(event.getKey()))
        {
            updateRollDenominator();
        }
        else if (TEST_MODE_KEY.equals(event.getKey()))
        {
            updateRollDenominator();
            // Re-check both custom files on either edge, reloading only those
            // that changed on disk. A forced full reload would queue its decodes
            // on the single executor ahead of the scream and make it play late.
            // A scare fired here runs the same check itself, ahead of its sound,
            // so a file swapped just now lands from the next scare on, not on
            // the one this enable fires.
            if (Boolean.parseBoolean(event.getNewValue())
                && client.getGameState() == GameState.LOGGED_IN
                && !isActive())
            {
                triggerJumpscare(null);
            }
            else
            {
                submit(this::refreshCustomAssetsIfChanged);
            }
        }
    }

    // Hand work to the shared client executor. Rejection only happens while the client is shutting
    // down, at which point dropping the task is the right outcome and must not surface as an
    // exception to the caller.
    private void submit(Runnable task)
    {
        try
        {
            executor.execute(task);
        }
        catch (RejectedExecutionException e)
        {
            if (log.isDebugEnabled())
            {
                log.debug("Executor rejected a jumpscare task, the client is shutting down");
            }
        }
    }

    // (Re)load the configured custom image on the executor, publishing into customImage. Runs off
    // the client thread so neither game ticks nor config edits ever wait on disk or GIF decoding.
    private void reloadCustomImage()
    {
        int gen = imageLoadGen.incrementAndGet();
        String configured = config.customImageFile();
        String name = configured == null ? "" : configured.trim();
        submit(() ->
        {
            AnimatedImage loaded = null;
            String status = null;
            long stamp = 0;
            if (!name.isEmpty())
            {
                stamp = stampOf(name);
                try
                {
                    Filepath imageFile = resolvePluginFile(name);
                    if (imageFile == null || !imageFile.isFile())
                    {
                        status = "file not found in " + pluginDir;
                    }
                    else
                    {
                        loaded = AnimatedImage.load(imageFile, MAX_ANIMATED_DIMENSION,
                            MAX_STATIC_DIMENSION);
                        if (log.isDebugEnabled())
                        {
                            log.debug("[asset] custom image {} load result={}", name, loaded != null);
                        }
                        status = loaded != null ? "loaded"
                            : "not a supported image format (PNG, JPG, GIF, BMP), or over "
                                + AnimatedImage.MAX_SOURCE_DIMENSION + " px on a side";
                    }
                    if (loaded == null)
                    {
                        log.warn("Could not load custom image from {}, the default will be used: {}", pluginDir, name);
                    }
                }
                catch (IOException e)
                {
                    // Not loaded: clear the stamp so the next scare's refresh
                    // retries instead of treating the file as handled.
                    stamp = 0;
                    status = "could not be read";
                    log.warn("Failed to read custom image, the default will be used: {}", name, e);
                }
            }
            if (running && gen == imageLoadGen.get())
            {
                customImage = loaded;
                customImageStatus = status;
                customImageStamp = stamp;
            }
        });
    }

    // (Re)load the configured custom WAV's raw bytes on the executor, publishing into
    // customSoundBytes. Raw rather than volume-scaled so the cache survives volume changes; scaling
    // happens in memory per trigger.
    private void reloadCustomSound()
    {
        int gen = soundLoadGen.incrementAndGet();
        String configured = config.customSoundFile();
        String name = configured == null ? "" : configured.trim();
        submit(() ->
        {
            byte[] loaded = null;
            String status = null;
            long stamp = 0;
            if (!name.isEmpty())
            {
                stamp = stampOf(name);
                try
                {
                    Filepath soundFile = resolvePluginFile(name);
                    if (soundFile != null && soundFile.isFile()
                        && soundFile.size() > MAX_CUSTOM_SOUND_BYTES)
                    {
                        status = "over " + MAX_CUSTOM_SOUND_BYTES / (1024 * 1024) + " MB";
                        log.warn("Custom sound is over {} MB, the default sound will be used: {}",
                            MAX_CUSTOM_SOUND_BYTES / (1024 * 1024), name);
                    }
                    else if (soundFile != null && soundFile.isFile())
                    {
                        try (InputStream in = soundFile.openInputStream())
                        {
                            loaded = in.readAllBytes();
                        }
                        if (isPlayable(loaded))
                        {
                            status = "loaded";
                            if (log.isDebugEnabled())
                            {
                                log.debug("[asset] custom sound {} loaded, {} bytes", name, loaded.length);
                            }
                        }
                        else
                        {
                            loaded = null;
                            status = "unsupported format";
                            log.warn("Custom sound is not a playable format, the default sound will be used: {}", name);
                        }
                    }
                    else
                    {
                        status = "file not found in " + pluginDir;
                        log.warn("Custom sound file not found in {}, the default sound will be used: {}", pluginDir, name);
                    }
                }
                catch (IOException e)
                {
                    // Not loaded: clear the stamp so the next scare's refresh
                    // retries instead of treating the file as handled.
                    stamp = 0;
                    status = "could not be read";
                    log.warn("Failed to read custom sound, the default sound will be used: {}", name, e);
                }
            }
            if (running && gen == soundLoadGen.get())
            {
                customSoundBytes = loaded;
                customSoundStatus = status;
                customSoundStamp = stamp;
            }
        });
    }

    // Returns true when the bytes are a RIFF/WAVE whose fmt chunk names an encoding the Java WAV
    // readers decode (PCM, IEEE float, A-law, mu-law or extensible) and that has a data chunk. Read
    // from the header, since the hub allows no audio API besides AudioPlayer.
    private static boolean isPlayable(byte[] wav)
    {
        if (wav.length < 44
            || wav[0] != 'R' || wav[1] != 'I' || wav[2] != 'F' || wav[3] != 'F'
            || wav[8] != 'W' || wav[9] != 'A' || wav[10] != 'V' || wav[11] != 'E')
        {
            return false;
        }

        boolean knownFormat = false;
        int pos = 12;
        while (pos + 8 <= wav.length)
        {
            long size = (wav[pos + 4] & 0xFFL) | (wav[pos + 5] & 0xFFL) << 8
                | (wav[pos + 6] & 0xFFL) << 16 | (wav[pos + 7] & 0xFFL) << 24;
            if (size > wav.length - pos - 8)
            {
                return false;
            }

            if (wav[pos] == 'f' && wav[pos + 1] == 'm' && wav[pos + 2] == 't' && wav[pos + 3] == ' ')
            {
                if (size < 16)
                {
                    return false;
                }
                int audioFormat = (wav[pos + 8] & 0xFF) | (wav[pos + 9] & 0xFF) << 8;
                knownFormat = audioFormat == 1 || audioFormat == 3 || audioFormat == 6
                    || audioFormat == 7 || audioFormat == 0xFFFE;
                if (!knownFormat)
                {
                    return false;
                }
            }
            else if (wav[pos] == 'd' && wav[pos + 1] == 'a' && wav[pos + 2] == 't' && wav[pos + 3] == 'a')
            {
                return knownFormat;
            }

            pos += 8 + (int) size + (int) (size & 1);
        }
        return false;
    }

    // Re-stat the configured custom files and reload any whose file changed (or appeared) since the
    // last load attempt. Runs on the executor per trigger, keeping file access off the trigger
    // path, and an unchanged broken file is not re-decoded every scare.
    private void refreshCustomAssetsIfChanged()
    {
        if (!running)
        {
            return;
        }
        String imageName = trimmed(config.customImageFile());
        if (!imageName.isEmpty() && stampOf(imageName) != customImageStamp)
        {
            if (log.isDebugEnabled())
            {
                log.debug("[asset] custom image {} changed on disk, reloading", imageName);
            }
            reloadCustomImage();
        }
        String soundName = trimmed(config.customSoundFile());
        if (!soundName.isEmpty() && stampOf(soundName) != customSoundStamp)
        {
            if (log.isDebugEnabled())
            {
                log.debug("[asset] custom sound {} changed on disk, reloading", soundName);
            }
            reloadCustomSound();
        }
    }

    // lastModified/length fingerprint of a plugin-folder file; -1 when it is missing. Collisions
    // only delay a reload until the next config change or plugin toggle, so mixing the two values
    // is good enough.
    private long stampOf(String name)
    {
        Filepath file = resolvePluginFile(name);
        if (file == null || !file.isFile())
        {
            return -1;
        }
        try
        {
            return file.getLastModifiedTime().toMillis() ^ (file.size() << 20);
        }
        catch (IOException e)
        {
            return -1;
        }
    }

    private static String trimmed(String value)
    {
        return value == null ? "" : value.trim();
    }

    // Show the epilepsy warning: accepting records the acknowledgement, declining switches flash
    // mode back off.
    private void confirmFlashMode()
    {
        // An earlier acceptance is still stored, so this flag is what keeps a
        // scare from flashing while the warning is open again.
        flashWarningPending = true;
        SwingUtilities.invokeLater(() ->
        {
            // Parented to the client canvas so the dialog opens on the client
            // window instead of centred on the monitor (or behind the client).
            int choice = JOptionPane.showConfirmDialog(client.getCanvas(),
                "Flash mode rapidly flashes bright colours, which can trigger seizures\n"
                    + "in people with photosensitive epilepsy.\n\nEnable flash mode anyway?",
                "Epilepsy warning",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
            if (log.isDebugEnabled())
            {
                log.debug("[dialog] flash mode warning answered yes={}", choice == JOptionPane.YES_OPTION);
            }
            if (choice == JOptionPane.YES_OPTION)
            {
                configManager.setConfiguration(CONFIG_GROUP, FLASH_ACK_KEY, true);
            }
            else
            {
                configManager.setConfiguration(CONFIG_GROUP, FLASH_MODE_KEY, false);
            }
            flashWarningPending = false;
        });
    }

    // Recompute the cached tick roll denominator, with the rule the tick applied when it read
    // config itself.
    private void updateRollDenominator()
    {
        rollDenominator = config.testMode()
            ? TEST_MODE_CHANCE
            : Math.max(1, config.chanceDenominator());
    }

    @Subscribe
    public void onGameTick(GameTick event)
    {
        if (client.getGameState() != GameState.LOGGED_IN)
        {
            return;
        }

        maybeAnnounceUpdate();

        // Don't stack scares while one is still showing.
        if (isActive())
        {
            return;
        }

        int denominator = rollDenominator;
        if (random.nextInt(denominator) == 0)
        {
            if (log.isDebugEnabled())
            {
                log.debug("[trigger] tick roll hit, chance=1/{}", denominator);
            }
            triggerJumpscare(null);
        }
    }

    @Subscribe
    public void onCommandExecuted(CommandExecuted event)
    {
        String command = event.getCommand();
        // ::stest is short enough that another plugin could claim it, so the
        // plugin-specific name is offered alongside it.
        if (!"stest".equalsIgnoreCase(command) && !"jumpscaretest".equalsIgnoreCase(command))
        {
            return;
        }

        // Plain ::stest previews the configured image/sound sources; an
        // argument forces the full bundled scary or happy set instead.
        JumpscareTheme forced = null;
        String[] args = event.getArguments();
        if (args != null && args.length > 0)
        {
            if ("happy".equalsIgnoreCase(args[0]) || "h".equalsIgnoreCase(args[0]))
            {
                forced = JumpscareTheme.HAPPY;
            }
            else if ("scary".equalsIgnoreCase(args[0]) || "s".equalsIgnoreCase(args[0]))
            {
                forced = JumpscareTheme.SCARY;
            }
        }
        if (log.isDebugEnabled())
        {
            log.debug("[trigger] command {} forced={}", command, forced);
        }
        triggerJumpscare(forced);
        if (forced == null)
        {
            reportTestStatus();
        }
    }

    // Chat summary of what plain ::stest just used, so users can see why a custom file isn't
    // playing without reading client.log. Only for the plain form, since the forced variants always
    // use the bundled sets.
    private void reportTestStatus()
    {
        chatMessageManager.queue(QueuedMessage.builder()
            .type(ChatMessageType.CONSOLE)
            .runeLiteFormattedMessage(new ChatMessageBuilder()
                .append("Jumpscare test. Image: ")
                .append(describeImageState())
                .append(", sound: ")
                .append(describeSoundState())
                .build())
            .build());
    }

    private String describeImageState()
    {
        // The flag the scare just fired with, so flash mode still waiting on
        // the epilepsy warning is not reported as drawn.
        if (activeFlash)
        {
            return "flash mode, the image is not drawn";
        }
        AssetSource source = config.imageSource();
        return describeSource(source.toString(), source == AssetSource.CUSTOM,
            config.customImageFile(), customImageStatus, "Default");
    }

    // Describes the sound the way the trigger path resolves it, so the line never contradicts what
    // was just heard.
    private String describeSoundState()
    {
        if (!config.soundEnabled())
        {
            return "off (Play sound unticked)";
        }
        if (config.volume() <= 0)
        {
            return "muted (volume 0)";
        }
        SoundSource source = config.soundSource();
        return describeSource(source.toString(), source == SoundSource.CUSTOM,
            config.customSoundFile(), customSoundStatus, "Alarm");
    }

    private static String describeSource(String label, boolean custom, String file, String status,
        String fallback)
    {
        if (!custom)
        {
            return label;
        }
        String name = trimmed(file);
        if (name.isEmpty())
        {
            return "Custom, but no file name is set (using " + fallback + ")";
        }
        if (status == null)
        {
            return "Custom (" + name + ": still loading, run ::stest again)";
        }
        if ("loaded".equals(status))
        {
            return "Custom (" + name + ")";
        }
        return "Custom (" + name + ": " + status + "), using " + fallback;
    }

    // Fire a jumpscare now: resolve the image to show, arm the timing window, and play the sound.
    // Called from the client thread by the tick and command handlers, and from the Swing thread
    // when Test Mode is switched on, so it only publishes fields and hands the slow work to the
    // executor. It does not throw.
    //
    // A non-null forced picks the full bundled scary or happy set (::stest args); null uses the
    // configured image and sound sources.
    void triggerJumpscare(JumpscareTheme forced)
    {
        submit(this::refreshCustomAssetsIfChanged);
        int duration = Math.min(MAX_DURATION_MS, Math.max(1, config.durationMs()));
        activeTheme = forced != null ? forced
            : (config.imageSource() == AssetSource.HAPPY
                ? JumpscareTheme.HAPPY : JumpscareTheme.SCARY);
        activeImage = resolveImage(forced);
        activeFlash = config.flashMode() && !flashWarningPending && Boolean.parseBoolean(
            configManager.getConfiguration(CONFIG_GROUP, FLASH_ACK_KEY));
        scareStartNanos = System.nanoTime();
        scareDeadlineNanos = System.nanoTime() + duration * 1_000_000L;
        if (log.isDebugEnabled())
        {
            log.debug("[trigger] scare started theme={} durationMs={} image={} sound={}",
                activeTheme, duration, activeImage != null, config.soundEnabled());
        }

        if (config.soundEnabled())
        {
            playScream(forced);
        }
    }

    private void playScream(JumpscareTheme forced)
    {
        int volume = config.volume();
        if (volume <= 0)
        {
            if (log.isDebugEnabled())
            {
                log.debug("[sound] skipped, volume {}", volume);
            }
            return;
        }

        // Squared for a perceptual curve: 50 gives a quarter of the amplitude,
        // 20 gives four percent of it.
        float amplitude = (volume / 100f) * (volume / 100f);

        byte[] wav = screamBytes(forced);
        if (wav == null)
        {
            if (log.isDebugEnabled())
            {
                log.debug("[sound] skipped, no sound bytes available");
            }
            return;
        }
        // Opening a clip acquires a mixer line and buffers the whole sound, so
        // it goes to the executor rather than the thread that fired the scare.
        submit(() -> playWav(wav, amplitude));
    }

    private void playWav(byte[] wav, float amplitude)
    {
        try
        {
            // AudioPlayer's gain parameter relies on the mixer exposing a MASTER_GAIN
            // control and is ignored where it doesn't; scaling the samples ourselves
            // works on every system, so prefer that and pass gain 0.
            byte[] scaled = scaleWavPcm16(wav, amplitude);
            if (scaled != null)
            {
                audioPlayer.play(new ByteArrayInputStream(scaled), 0f);
            }
            else
            {
                // Unrecognized WAV flavour (custom file): let AudioPlayer decode it
                // and fall back to mixer gain. The dB comes from the same squared
                // amplitude, so both paths land on one curve. -80 is the floor
                // MASTER_GAIN controls advertise; a lower request would be refused
                // outright and leave the clip at full volume.
                float gainDb = (float) Math.max(-80.0, 20.0 * Math.log10(amplitude));
                audioPlayer.play(new ByteArrayInputStream(wav), gainDb);
            }
        }
        catch (Exception e)
        {
            // Includes IOException, UnsupportedAudioFileException, LineUnavailableException.
            log.warn("Failed to play jumpscare sound", e);
        }
    }

    // The WAV bytes for this trigger, read from the caches filled at startup and by
    // reloadCustomSound(). Null only when the bundled resource was missing at startup, which is
    // already logged.
    private byte[] screamBytes(JumpscareTheme forced)
    {
        SoundSource source = forced == JumpscareTheme.HAPPY ? SoundSource.HAPPY
            : forced == JumpscareTheme.SCARY ? SoundSource.DEFAULT
            : config.soundSource();

        if (source == SoundSource.CUSTOM)
        {
            // Preloaded by reloadCustomSound(); null (unset/unloadable, already
            // logged at load time) falls through to the bundled alarm.
            byte[] custom = customSoundBytes;
            if (custom != null)
            {
                return custom;
            }
        }

        switch (source)
        {
            case HAPPY:
                return bundledHappyBytes;
            case STINGER:
                return bundledStingerBytes;
            default:
                return bundledAlarmBytes;
        }
    }

    // Multiply every sample of a 16-bit PCM RIFF/WAVE by amplitude, returning a scaled copy with
    // the original headers intact. Returns null when the bytes are not a WAV flavour this parser
    // understands (caller falls back to mixer gain).
    private static byte[] scaleWavPcm16(byte[] wav, float amplitude)
    {
        if (amplitude >= 0.999f)
        {
            return wav;
        }
        if (wav.length < 44
            || wav[0] != 'R' || wav[1] != 'I' || wav[2] != 'F' || wav[3] != 'F'
            || wav[8] != 'W' || wav[9] != 'A' || wav[10] != 'V' || wav[11] != 'E')
        {
            return null;
        }

        byte[] out = wav.clone();
        boolean pcm16 = false;
        int pos = 12;
        while (pos + 8 <= out.length)
        {
            // Read as an unsigned 32-bit value into a long. Kept out of an int so
            // a chunk claiming close to 2^31 bytes cannot wrap the bounds check
            // and walk the loop off the end of the array.
            long size = (out[pos + 4] & 0xFFL) | (out[pos + 5] & 0xFFL) << 8
                | (out[pos + 6] & 0xFFL) << 16 | (out[pos + 7] & 0xFFL) << 24;
            if (size > out.length - pos - 8)
            {
                return null;
            }

            if (out[pos] == 'f' && out[pos + 1] == 'm' && out[pos + 2] == 't' && out[pos + 3] == ' ')
            {
                if (size < 16)
                {
                    return null;
                }
                int audioFormat = (out[pos + 8] & 0xFF) | (out[pos + 9] & 0xFF) << 8;
                int bitsPerSample = (out[pos + 22] & 0xFF) | (out[pos + 23] & 0xFF) << 8;
                if (audioFormat != 1 || bitsPerSample != 16)
                {
                    return null;
                }
                pcm16 = true;
            }
            else if (out[pos] == 'd' && out[pos + 1] == 'a' && out[pos + 2] == 't' && out[pos + 3] == 'a')
            {
                if (!pcm16)
                {
                    return null;
                }
                int end = pos + 8 + (int) size;
                for (int i = pos + 8; i + 1 < end; i += 2)
                {
                    int sample = (short) ((out[i] & 0xFF) | out[i + 1] << 8);
                    sample = Math.max(Short.MIN_VALUE,
                        Math.min(Short.MAX_VALUE, Math.round(sample * amplitude)));
                    out[i] = (byte) sample;
                    out[i + 1] = (byte) (sample >> 8);
                }
                return out;
            }

            // Chunks are word-aligned; odd sizes are padded with one byte.
            pos += 8 + (int) size + (int) (size & 1);
        }
        return null;
    }

    // Resolve which image to draw for this trigger from the configured source (or the forced
    // bundled set for ::stest args). Custom falls back to the default image when it was missing or
    // unreadable at preload time.
    private AnimatedImage resolveImage(JumpscareTheme forced)
    {
        AssetSource source = forced == JumpscareTheme.HAPPY ? AssetSource.HAPPY
            : forced == JumpscareTheme.SCARY ? AssetSource.DEFAULT
            : config.imageSource();

        if (source == AssetSource.HAPPY)
        {
            return bundledHappy;
        }

        if (source == AssetSource.CUSTOM)
        {
            AnimatedImage custom = customImage;
            if (custom != null)
            {
                return custom;
            }
        }

        return bundledScary;
    }

    // Resolve a configured file name inside the plugin's data folder. Only files within that folder
    // are ever read; a name that escapes it (e.g. via "..") resolves to null.
    private Filepath resolvePluginFile(String name)
    {
        Filepath dir = pluginDir;
        if (dir == null)
        {
            return null;
        }
        try
        {
            return dir.join(name);
        }
        catch (IllegalArgumentException e)
        {
            return null;
        }
    }

    private AnimatedImage loadBundledImage(String resource)
    {
        try (InputStream in = getClass().getResourceAsStream(resource))
        {
            if (in == null)
            {
                log.error("Bundled {} resource not found on classpath", resource);
                return null;
            }
            return AnimatedImage.of(ImageIO.read(in));
        }
        catch (IOException e)
        {
            log.error("Failed to load bundled {}", resource, e);
            return null;
        }
    }

    private byte[] loadBundledBytes(String resource)
    {
        try (InputStream in = getClass().getResourceAsStream(resource))
        {
            if (in == null)
            {
                log.error("Bundled {} resource not found on classpath", resource);
                return null;
            }
            return in.readAllBytes();
        }
        catch (IOException e)
        {
            log.error("Failed to load bundled {}", resource, e);
            return null;
        }
    }

    // Returns true if a scare is currently within its display window.
    boolean isActive()
    {
        long deadline = scareDeadlineNanos;
        return deadline != 0 && System.nanoTime() - deadline < 0;
    }

    long getScareStartNanos()
    {
        return scareStartNanos;
    }

    boolean isFlashActive()
    {
        return activeFlash;
    }

    AnimatedImage getActiveImage()
    {
        return activeImage;
    }

    JumpscareTheme getActiveTheme()
    {
        return activeTheme;
    }
}
