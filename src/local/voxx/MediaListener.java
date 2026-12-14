package local.voxx;

import android.service.notification.NotificationListenerService;

/**
 * Empty notification listener. Its only purpose is to hold notification access, which is what
 * lets VOXX read active media sessions and therefore know which app is producing audio.
 */
public class MediaListener extends NotificationListenerService {
}
