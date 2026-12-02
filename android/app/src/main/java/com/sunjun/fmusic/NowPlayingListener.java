package com.sunjun.fmusic;

import android.app.Notification;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 取得正在播放会话的资格，并记住媒体通知上的歌名。 */
public class NowPlayingListener extends NotificationListenerService {

    static final class Clip {
        final String packageName;
        final String title;
        final String text;

        Clip(String packageName, String title, String text) {
            this.packageName = packageName == null ? "" : packageName;
            this.title = title == null ? "" : title;
            this.text = text == null ? "" : text;
        }
    }

    static volatile List<Clip> clips = Collections.emptyList();

    @Override
    public void onListenerConnected() {
        publish();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        publish();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        publish();
    }

    private void publish() {
        StatusBarNotification[] all;
        try {
            all = getActiveNotifications();
        } catch (Exception error) {
            return;
        }
        List<Clip> next = new ArrayList<>();
        if (all != null) {
            for (StatusBarNotification item : all) {
                if (item == null || getPackageName().equals(item.getPackageName())) continue;
                Notification notice = item.getNotification();
                if (notice == null || notice.extras == null) continue;
                String template = String.valueOf(notice.extras.getString(Notification.EXTRA_TEMPLATE));
                boolean media = Notification.CATEGORY_TRANSPORT.equals(notice.category) || template.contains("MediaStyle");
                if (!media) continue;
                CharSequence title = notice.extras.getCharSequence(Notification.EXTRA_TITLE);
                CharSequence text = notice.extras.getCharSequence(Notification.EXTRA_TEXT);
                next.add(new Clip(item.getPackageName(), title == null ? "" : title.toString(), text == null ? "" : text.toString()));
            }
        }
        clips = next;
    }
}
