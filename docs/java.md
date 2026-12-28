# Using KitePlayer from Java

On Android and the desktop JVM, `KitePlayerJava` wraps the player for Java code. Listeners run on
an executor that you choose, every suspending call returns a `CompletableFuture`, and times are in
milliseconds where Kotlin takes a `Duration`:

```java
KitePlayerJava player;
try {
    player = KitePlayerJava.create();
} catch (PlaybackException noPlayerHere) {
    statusView.setText(noPlayerHere.getMessage());
    return;
}
player.addListener(new KitePlayerListener() {
    @Override
    public void onState(PlayerSnapshot state) {
        statusView.setText(state.getStatus().name());
    }

    @Override
    public void onProgress(Progress progress) {
        seekBar.setProgress((int) progress.getPositionMillis());
    }
}, ContextCompat.getMainExecutor(context));

player.openAsync(new MediaItemBuilder("https://example.com/movie.mkv").build())
        .thenRun(() -> player.getPlayer().play())
        .exceptionally(failure -> {
            // The cause is the PlaybackException, whose getError() says what failed
            String reason = failure.getCause().getMessage();
            ContextCompat.getMainExecutor(context).execute(() -> statusView.setText(reason));
            return null;
        });

// When the screen goes away:
player.close();
```

Canceling a future cancels its call. The other calls, such as `play()`, `pause()` and
`setVolume(float)`, are on `getPlayer()`. A listener only receives the events that happen after you
add it.

`addSubtitleTrackAsync(title)` adds a track of your own lines, and `KitePlayerJava.subtitleLine(text, from, to)`
makes a line with times in milliseconds. `setSubtitleLineFilter((track, line) -> ...)` changes lines before they
show, and answers a `CompletableFuture` of the lines.

`subtitleLines(track, executor, onLines)` calls you with the lines of a subtitle track as the player
reads them, until the item ends or you close what it returns.

A resolver that looks up each item's address when it opens takes a function that returns a future:

```java
PlayerConfigBuilder config = new PlayerConfigBuilder();
config.setItemResolver(KitePlayerJava.itemResolver(
        item -> service.addressOf(item.getUri()).thenApply(address -> new MediaItemBuilder(address).build()),
        item -> 5 * 60_000L)); // How long an address works
```

The list of where each film was stopped is kept in a file like this:

```java
KitePlayerJava.loadWatchHistoryAsync(
    () -> Files.exists(file) ? readText(file) : null,
    text -> writeText(file, text)
).thenAccept(history -> config.setWatchHistory(history));
```

On Android, Java attaches the media session and its notification with builders of their own:

```java
MediaNotificationOptions options = new MediaNotificationOptionsBuilder(R.drawable.ic_notification)
        .pausedForegroundTimeoutMillis(600_000)
        .build();
KitePlayerMediaSession.attach(player.getPlayer(), context, options);
```

Do not use a type marked `@KitePlayerInternalApi` from Java. Those types are shared between
KitePlayer's own modules and can change in any release. Java sees the types, but not the marked
functions and properties.
