import io.github.yuroyami.kiteplayer.KitePlayerJava;
import io.github.yuroyami.kiteplayer.MediaItemBuilder;
import io.github.yuroyami.kiteplayer.PlaybackException;
import io.github.yuroyami.kiteplayer.PlayerMemento;
import io.github.yuroyami.kiteplayer.PlayerSnapshot;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * A desktop app as small as one can be: it opens the address it is given, plays, and says what it saw.
 * scripts/verify-desktop-proguard.py shrinks it with ProGuard and runs it (#1740).
 */
public final class Probe {
    public static void main(String[] args) throws Exception {
        KitePlayerJava java = KitePlayerJava.create();
        try {
            java.openAsync(new MediaItemBuilder(args[0]).build()).get(60, TimeUnit.SECONDS);
            java.getPlayer().play();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            PlayerSnapshot now = java.getPlayer().getState().getValue();
            while (System.nanoTime() < until && (java.positionMillis() < 1000 || now.getSubtitleTypesetter() == null)) {
                Thread.sleep(50);
                now = java.getPlayer().getState().getValue();
                if (now.getError() != null) break;
            }
            System.out.println("position " + java.positionMillis());
            System.out.println("typesetter " + now.getSubtitleTypesetter());
            System.out.println("error " + now.getError());
            // Reading it back asks enums for their values by reflection.
            PlayerMemento saved = java.getPlayer().memento();
            try {
                System.out.println("restored " + saved.equals(PlayerMemento.Companion.fromProperties(saved.asProperties())));
            } catch (RuntimeException broken) {
                System.out.println("restored " + broken);
            }
            // A name an app prints in its log, which only the rules keep readable.
            java.stopAsync().get(30, TimeUnit.SECONDS);
            try {
                java.openAsync(new MediaItemBuilder("/nowhere/at-all.mp4").build()).get(60, TimeUnit.SECONDS);
            } catch (ExecutionException refused) {
                PlaybackException why = (PlaybackException) refused.getCause();
                System.out.println("refused " + why.getError().getClass().getSimpleName());
            }
        } finally {
            java.closeAsync().get(30, TimeUnit.SECONDS);
        }
        System.exit(0);
    }
}
