package com.yuesf.grader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 批改前台服务。
 *
 * 之前批改跑在 Activity 的裸线程里，Activity 一销毁（用户退出 App、系统回收），
 * 线程被杀掉，批改就断在半路，回来什么都看不到。
 *
 * 现在批改交给前台服务：
 * - 有一条常驻通知，用户知道 App 还在批改
 * - Activity 退出不影响批改继续跑
 * - 批完 / 失败都会写回任务状态文件，App 重新打开能恢复
 */
public class GradeService extends Service {

    public static final String ACTION_START = "com.yuesf.grader.START";
    public static final String ACTION_CANCEL = "com.yuesf.grader.CANCEL";
    public static final String EXTRA_IMG = "img";
    public static final String EXTRA_URI = "uri";
    public static final String EXTRA_ID = "jobId";

    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL_ID = "grade";

    /** 批改线程是否在跑。 */
    private static volatile boolean running = false;
    private static volatile GradeService current = null;

    public static boolean isRunning() { return running; }

    /** 启动一次批改。 */
    public static void start(Context c, String imgPath, String uri, String jobId) {
        Intent i = new Intent(c, GradeService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_IMG, imgPath);
        i.putExtra(EXTRA_URI, uri);
        i.putExtra(EXTRA_ID, jobId);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    /** 取消当前批改（用户点通知上的「取消」或放弃）。 */
    public static void cancel(Context c) {
        Intent i = new Intent(c, GradeService.class);
        i.setAction(ACTION_CANCEL);
        c.startService(i);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_CANCEL.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        final String imgPath = intent == null ? "" : intent.getStringExtra(EXTRA_IMG);
        final String uri = intent == null ? "" : intent.getStringExtra(EXTRA_URI);
        final String jobId = intent == null ? "" : intent.getStringExtra(EXTRA_ID);

        makeChannel();
        startForeground(NOTIF_ID, buildNotification("正在批改…", "正在读取图片"));

        if (running) {
            return START_NOT_STICKY;
        }
        running = true;
        current = this;

        new Thread(() -> {
            try {
                Grader.run(this, imgPath, uri, jobId);
            } catch (Throwable e) {
                Model.log("批改服务异常：" + (e == null ? "未知" : e.toString()));
            } finally {
                running = false;
                current = null;
                stopForeground(true);
                stopSelf();
            }
        }).start();

        return START_NOT_STICKY;
    }

    /** 更新通知上的阶段文案。 */
    static void updateStage(String stage) {
        GradeService s = current;
        if (s == null) return;
        try {
            NotificationManager nm = (NotificationManager) s.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, s.buildNotification("正在批改…", stage));
        } catch (Exception ignored) {
        }
    }

    void makeChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "批改进度",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("显示拍照阅卷的批改进度");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Exception ignored) {
        }
    }

    Notification buildNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent cancel = new Intent(this, GradeService.class);
        cancel.setAction(ACTION_CANCEL);
        PendingIntent pc = PendingIntent.getService(this, 1, cancel,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "取消", pc).build());
        return b.build();
    }
}
