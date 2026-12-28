package pbmap.map;

import net.minecraft.network.chat.Component;

/** What a sharing request is doing now. The total is 0 unless the stage counts map tiles. */
record ShareStage(String text, int done, int total) {
    private static final int BAR_CELLS = 20;
    static final ShareStage QUEUED = new ShareStage("Waiting to start…"),
            CHECKING = new ShareStage("Checking the shared map…"),
            VERIFYING = new ShareStage("Waiting for you to verify the upload."),
            SETTLING = new ShareStage("Waiting for an earlier upload to finish."),
            UPLOADING = new ShareStage("Uploading…"),
            REVOKING = new ShareStage("Revoking the shared map…");

    private ShareStage(String text) { this(text, 0, 0); }

    static ShareStage predicting(int done, int total) { return new ShareStage("Generating map", done, total); }

    /** The console keeps every line, so it skips most tiles and the stages that have their own message. */
    boolean logged() {
        if (total == 0) return this == UPLOADING;
        int maxUpdates = total > 100 ? 20 : 10;
        return done == 0 || done * maxUpdates / total > (done - 1) * maxUpdates / total;
    }

    Component line() {
        if (total == 0) return Chat.line(text);
        int filled = done * BAR_CELLS / total;
        return Chat.line(text + " [")
                .append(Component.literal("|".repeat(filled)).withColor(0x55FF55))
                .append(Component.literal(".".repeat(BAR_CELLS - filled)).withColor(0xAAAAAA))
                .append("] " + done * 100 / total + "% " + done + "/" + total);
    }
}
