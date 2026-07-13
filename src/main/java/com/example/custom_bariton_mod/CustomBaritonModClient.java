package com.example.custom_bariton_mod;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.utils.input.Input;

public class CustomBaritonModClient implements ClientModInitializer {

    // ---- Tunables ----
    private static final int CHECK_INTERVAL_TICKS   = 20;   // how often to sample position (1s)
    private static final int STUCK_THRESHOLD_TICKS  = 100;  // how long without movement = stuck (5s)
    private static final double MOVE_EPSILON        = 0.3;  // min distance to count as "moved"
    private static final int BACKUP_TICKS           = 20;   // how long to walk backward (1s)
    private static final int JUMP_BACKUP_TICKS      = 25;   // fallback: back+jump duration
    private static final int POST_RECOVERY_BUFFER   = 10;   // pause before restarting task

    // ---- State machine ----
    private enum State { IDLE, WATCHING, RECOVER_BACK, RECOVER_JUMP_BACK, COOLDOWN }
    private State state = State.IDLE;

    private String lastCommand = null;
    private Vec3d lastPos = null;
    private int stuckTicks = 0;
    private int sampleTickCounter = 0;
    private int actionTickCounter = 0;
    private boolean triedPlainBackupThisEvent = false;

    @Override
    public void onInitializeClient() {

        // Intercept "$" prefixed chat -> run as Baritone command, don't send to server
        ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
            if (message.startsWith("$")) {
                String command = message.substring(1).trim();
                if (!command.isEmpty()) {
                    lastCommand = command;
                    runBaritoneCommand(command);
                }
                return false; // cancel actual chat send
            }
            return true; // let normal chat through
        });

        // Single persistent watchdog loop
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(MinecraftClient client) {
        if (client.player == null) return;

        switch (state) {
            case IDLE:
                // Nothing to watch until a command starts a Baritone process
                if (isBaritoneActive()) {
                    lastPos = client.player.getPos();
                    stuckTicks = 0;
                    sampleTickCounter = 0;
                    state = State.WATCHING;
                }
                break;

            case WATCHING:
                watchForStuck(client);
                break;

            case RECOVER_BACK:
                runBackupTimer(client, false);
                break;

            case RECOVER_JUMP_BACK:
                runBackupTimer(client, true);
                break;

            case COOLDOWN:
                actionTickCounter++;
                if (actionTickCounter >= POST_RECOVERY_BUFFER) {
                    if (lastCommand != null) {
                        runBaritoneCommand(lastCommand);
                    }
                    state = State.IDLE;
                }
                break;
        }
    }

    private void watchForStuck(MinecraftClient client) {
        if (!isBaritoneActive()) {
            // task finished or was stopped elsewhere
            state = State.IDLE;
            return;
        }

        sampleTickCounter++;
        if (sampleTickCounter < CHECK_INTERVAL_TICKS) return;
        sampleTickCounter = 0;

        Vec3d currentPos = client.player.getPos();
        if (lastPos != null && currentPos.distanceTo(lastPos) < MOVE_EPSILON) {
            stuckTicks += CHECK_INTERVAL_TICKS;
        } else {
            stuckTicks = 0;
        }
        lastPos = currentPos;

        if (stuckTicks >= STUCK_THRESHOLD_TICKS) {
            stuckTicks = 0;
            beginRecovery(client, false); // first attempt: plain backup
        }
    }

    private void beginRecovery(MinecraftClient client, boolean withJump) {
        IBaritone baritone = getBaritone();
        notify(withJump ? "§eStill stuck — backing up with jump" : "§eStuck detected — backing up");

        baritone.getPathingBehavior().cancelEverything();
        baritone.getCommandManager().execute("stop");

        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
        if (withJump) {
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
        }

        actionTickCounter = 0;
        state = withJump ? State.RECOVER_JUMP_BACK : State.RECOVER_BACK;
    }

    private void runBackupTimer(MinecraftClient client, boolean withJump) {
        actionTickCounter++;
        int duration = withJump ? JUMP_BACKUP_TICKS : BACKUP_TICKS;

        if (actionTickCounter >= duration) {
            IBaritone baritone = getBaritone();
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, false);
            if (withJump) {
                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
            }

            // Check if that actually moved us
            Vec3d posAfterBackup = client.player.getPos();
            boolean moved = lastPos == null || posAfterBackup.distanceTo(lastPos) >= MOVE_EPSILON;
            lastPos = posAfterBackup;

            if (!moved && !withJump) {
                // First plain backup didn't help -> escalate to backup+jump
                beginRecovery(client, true);
                return;
            }

            // Either it moved, or we already tried the jump fallback -> restart task
            actionTickCounter = 0;
            state = State.COOLDOWN;
        }
    }

    private boolean isBaritoneActive() {
    IBaritone baritone = getBaritone();
    return baritone.getPathingBehavior().isPathing()
            || baritone.getPathingBehavior().hasPath();
}

    private IBaritone getBaritone() {
        return BaritoneAPI.getProvider().getPrimaryBaritone();
    }

    private void runBaritoneCommand(String command) {
        getBaritone().getCommandManager().execute(command);
    }

    private void notify(String msg) {
        MinecraftClient.getInstance().inGameHud.getChatHud().addMessage(Text.literal(msg));
    }
}
