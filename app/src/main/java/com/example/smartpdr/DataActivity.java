package com.example.smartpdr;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.hardware.Sensor;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.github.mikephil.charting.charts.LineChart;
import com.github.mikephil.charting.components.XAxis;
import com.github.mikephil.charting.components.YAxis;
import com.github.mikephil.charting.data.Entry;
import com.github.mikephil.charting.data.LineData;
import com.github.mikephil.charting.data.LineDataSet;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Locale;

/**
 * 传感器数据监控界面 Activity，负责：
 * <ul>
 *   <li>接收 {@link SensorService} 广播，将加速度计、陀螺仪、磁力计、姿态角数据实时绘制为折线图</li>
 *   <li>以 {@value MIN_DRAW_INTERVAL_MS} ms 节流限制折线图刷新频率，防止 UI 线程过载</li>
 *   <li>将原始传感器数据按 CSV 格式写入外部存储文件，支持随时开始/停止保存</li>
 * </ul>
 *
 * <p>本 Activity 在 {@link #onCreate} 中注册广播接收器，在 {@link #onDestroy} 中注销，
 * 与 {@link MainActivity} 不同，此处不使用 onResume/onPause 管理 Receiver，
 * 因为数据监控界面存活期间需要持续接收传感器数据。</p>
 */
public class DataActivity extends AppCompatActivity {

    /**
     * 文件写入缓冲刷新间隔：每累计写入 {@value} 条数据后执行一次 flush()。
     * 值越大写入效率越高，但异常断电时丢失数据越多；50 是效率与安全性的折中。
     */
    private static final int FLUSH_INTERVAL = 50;

    /**
     * 折线图绘制节流间隔（毫秒）。
     * SensorService 采样率约 50 Hz（20 ms/次），若每次广播都重绘图表，
     * UI 线程将被图表渲染占满；限制为 50 ms（20 fps）可显著降低 CPU 占用。
     */
    private static final long MIN_DRAW_INTERVAL_MS = 50L;

    /**
     * 折线图 X 轴可见时间窗口（秒）。
     * 超过该窗口的旧数据点将被移除，保持图表始终显示最近 {@value} 秒的数据。
     */
    private static final float VISIBLE_WINDOW_SECONDS = 10f;

    // -------- 文件写入器 --------
    /** 加速度计数据文件写入器，{@code null} 表示当前未保存 */
    private FileWriter accWriter;
    /** 陀螺仪数据文件写入器，{@code null} 表示当前未保存 */
    private FileWriter gyroWriter;
    /** 磁力计数据文件写入器，{@code null} 表示当前未保存 */
    private FileWriter magWriter;

    // -------- 折线图控件 --------
    private LineChart chartAcc;   // 加速度计三轴折线图
    private LineChart chartGyro;  // 陀螺仪三轴折线图
    private LineChart chartMag;   // 磁力计三轴折线图
    private LineChart chartAtt;   // 姿态角（Yaw/Pitch/Roll）折线图

    // -------- 广播与状态 --------
    /** 接收 SensorService 传感器数据广播的 Receiver */
    private BroadcastReceiver sensorReceiver;

    /** 标记广播接收器是否已注册，防止 onDestroy 重复注销导致异常 */
    private boolean receiverRegistered = false;

    /** 当前是否正在向文件保存数据，控制 {@link #saveData} 的写入逻辑 */
    private boolean isSaving = false;

    // -------- 绘图节流时间戳 --------
    // 各路图表上次实际执行绘制的时间戳（SystemClock.elapsedRealtime()，毫秒）
    private long lastAccDrawAt  = 0L;
    private long lastGyroDrawAt = 0L;
    private long lastMagDrawAt  = 0L;
    private long lastAttDrawAt  = 0L;

    // -------- 文件写入计数器 --------
    // 记录自上次 flush 以来各路传感器已写入但尚未刷盘的条数
    private int pendingAccWrites  = 0;
    private int pendingGyroWrites = 0;
    private int pendingMagWrites  = 0;

    // -------- 界面控件 --------
    private Button   saveBtn;   // "保存到文件" 按钮
    private Button   stopBtn;   // "停止保存" 按钮
    private TextView textAcc;   // 加速度计实时数值文本
    private TextView textGyro;  // 陀螺仪实时数值文本
    private TextView textMag;   // 磁力计实时数值文本
    private TextView textAtt;   // 姿态角实时数值文本
    private TextView textStep;  // 步数与步态状态文本

    // -------- 传感器可用性标志 --------
    // 由 SensorService 的 type==-1 广播初始化，用于在 updateStepText 中显示缺传感器警告
    private boolean hasAccelerometer = true;
    private boolean hasGyroscope     = true;
    private boolean hasMagnetometer  = true;

    // ====================================================
    //  生命周期
    // ====================================================

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_data);

        // 适配系统状态栏/导航栏，避免内容被遮挡
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        // 绑定布局控件
        saveBtn   = findViewById(R.id.btn_save);
        stopBtn   = findViewById(R.id.btn_stop);
        chartAcc  = findViewById(R.id.chartAcc);
        chartGyro = findViewById(R.id.chartGyro);
        chartMag  = findViewById(R.id.chartMag);
        chartAtt  = findViewById(R.id.chartAtt);
        textAcc   = findViewById(R.id.textAcc);
        textGyro  = findViewById(R.id.textGyro);
        textMag   = findViewById(R.id.textMag);
        textAtt   = findViewById(R.id.textAtt);
        textStep  = findViewById(R.id.textStep);

        // 初始化四路折线图（统一配置：关闭描述、禁止触控缩放、隐藏 X 轴标签）
        initChart(chartAcc);
        initChart(chartGyro);
        initChart(chartMag);
        initChart(chartAtt);

        // 构建并注册传感器数据广播接收器
        sensorReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // 提取广播公共字段
                int   type        = intent.getIntExtra("type", 0);
                float time        = (float) intent.getDoubleExtra("time", 0d); // 相对启动时刻的秒数
                float x           = intent.getFloatExtra("x", 0f);
                float y           = intent.getFloatExtra("y", 0f);
                float z           = intent.getFloatExtra("z", 0f);
                int   stepCount   = intent.getIntExtra("stepCount", 0);
                boolean stepDetected = intent.getBooleanExtra("stepDetected", false);

                // type == -1 是服务状态广播（非传感器数据），只更新传感器可用性标志和步态文本
                if (type == -1) {
                    hasAccelerometer = intent.getBooleanExtra("hasAccelerometer", true);
                    hasGyroscope     = intent.getBooleanExtra("hasGyroscope", true);
                    hasMagnetometer  = intent.getBooleanExtra("hasMagnetometer", true);
                    updateStepText(stepCount, stepDetected);
                    return;
                }

                // 每条传感器广播都刷新步态信息栏
                updateStepText(stepCount, stepDetected);

                // 按传感器类型分发处理：写文件 + 节流绘图
                switch (type) {
                    case Sensor.TYPE_ACCELEROMETER:
                        saveData("ACC", time, x, y, z);
                        // 节流：距上次绘制不足 50 ms 则跳过本次重绘
                        if (shouldDrawAcc()) {
                            updateAccChart(time, x, y, z);
                        }
                        break;

                    case Sensor.TYPE_GYROSCOPE:
                        saveData("GYRO", time, x, y, z);
                        if (shouldDrawGyro()) {
                            updateGyroChart(time, x, y, z);
                        }
                        // 陀螺仪广播中附带了姿态角数据（由 OrientationEstimator 计算）
                        if (intent.getBooleanExtra("hasAttitude", false) && shouldDrawAtt()) {
                            float yaw   = intent.getFloatExtra("yaw",   0f);
                            float pitch = intent.getFloatExtra("pitch", 0f);
                            float roll  = intent.getFloatExtra("roll",  0f);
                            updateAttitude(time, yaw, pitch, roll);
                        }
                        break;

                    case Sensor.TYPE_MAGNETIC_FIELD:
                        saveData("MAG", time, x, y, z);
                        if (shouldDrawMag()) {
                            updateMagChart(time, x, y, z);
                        }
                        break;

                    default:
                        break;
                }
            }
        };

        saveBtn.setOnClickListener(v -> showSaveDialog());
        stopBtn.setOnClickListener(v -> stopSave());

        // 注册广播接收器（Android 13+ 需显式声明不导出）
        IntentFilter filter = new IntentFilter(SensorService.ACTION_SENSOR);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sensorReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(sensorReceiver, filter);
        }
        receiverRegistered = true;
    }

    /**
     * Activity 销毁时确保文件完整保存并注销广播接收器。
     * <p>
     * {@link #stopSave()} 会强制 flush 并 close 所有 FileWriter，
     * 防止用户直接按返回键时末尾数据丢失在缓冲区中。
     * </p>
     */
    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopSave(); // 强制落盘，避免缓冲数据丢失
        if (receiverRegistered) {
            unregisterReceiver(sensorReceiver);
            receiverRegistered = false;
        }
    }

    // ====================================================
    //  绘图节流
    // ====================================================

    /**
     * 判断加速度计图表当前是否允许执行重绘。
     * <p>
     * 若距上次绘制时间不足 {@value MIN_DRAW_INTERVAL_MS} ms 则返回 {@code false}（节流）；
     * 否则更新时间戳并返回 {@code true}（允许绘制）。
     * 四路图表各自维护独立时间戳，互不影响。
     * </p>
     *
     * @return {@code true} 表示可以执行绘制
     */
    private boolean shouldDrawAcc() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastAccDrawAt < MIN_DRAW_INTERVAL_MS) {
            return false;
        }
        lastAccDrawAt = now;
        return true;
    }

    /**
     * 判断陀螺仪图表当前是否允许执行重绘，逻辑同 {@link #shouldDrawAcc()}。
     *
     * @return {@code true} 表示可以执行绘制
     */
    private boolean shouldDrawGyro() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastGyroDrawAt < MIN_DRAW_INTERVAL_MS) {
            return false;
        }
        lastGyroDrawAt = now;
        return true;
    }

    /**
     * 判断磁力计图表当前是否允许执行重绘，逻辑同 {@link #shouldDrawAcc()}。
     *
     * @return {@code true} 表示可以执行绘制
     */
    private boolean shouldDrawMag() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastMagDrawAt < MIN_DRAW_INTERVAL_MS) {
            return false;
        }
        lastMagDrawAt = now;
        return true;
    }

    /**
     * 判断姿态角图表当前是否允许执行重绘，逻辑同 {@link #shouldDrawAcc()}。
     *
     * @return {@code true} 表示可以执行绘制
     */
    private boolean shouldDrawAtt() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastAttDrawAt < MIN_DRAW_INTERVAL_MS) {
            return false;
        }
        lastAttDrawAt = now;
        return true;
    }

    // ====================================================
    //  折线图初始化与数据更新
    // ====================================================

    /**
     * 初始化单个 MPAndroidChart 折线图的通用配置。
     * <ul>
     *   <li>白色背景，关闭描述标签与网格背景</li>
     *   <li>禁用触控缩放（防止用户误操作影响实时滚动）</li>
     *   <li>隐藏 X 轴刻度标签（时间轴由视图自动滑动，无需显示具体数值）</li>
     *   <li>保留左侧 Y 轴网格线，禁用右侧 Y 轴</li>
     * </ul>
     *
     * @param chart 待初始化的 LineChart 控件
     */
    private void initChart(LineChart chart) {
        LineData data = new LineData();
        chart.setData(data);
        chart.setBackgroundColor(Color.WHITE);
        chart.setDrawGridBackground(false);
        chart.getDescription().setEnabled(false); // 隐藏右下角描述文字
        chart.setTouchEnabled(false);             // 禁止手势缩放/平移
        chart.setScaleEnabled(false);

        XAxis xAxis = chart.getXAxis();
        xAxis.setDrawLabels(false);    // 隐藏 X 轴数值标签
        xAxis.setDrawGridLines(false); // 隐藏 X 轴网格线，保持图表简洁

        YAxis leftAxis = chart.getAxisLeft();
        leftAxis.setDrawGridLines(true); // 保留 Y 轴水平网格线，便于读值

        chart.getAxisRight().setEnabled(false); // 禁用右侧 Y 轴，避免双轴干扰
        chart.invalidate(); // 强制刷新以应用配置
    }

    /**
     * 向折线图添加一组新数据点并维护滑动时间窗口。
     * <p>
     * 首次调用时自动创建 X（红）、Y（绿）、Z（蓝）三条数据集。
     * 每次添加新点后，移除所有 X 坐标早于 {@code time - VISIBLE_WINDOW_SECONDS} 的旧点，
     * 保持图表仅显示最近 {@value VISIBLE_WINDOW_SECONDS} 秒的数据。
     * </p>
     *
     * @param chart  目标折线图控件
     * @param time   当前数据点的时间戳（秒，相对于服务启动时刻）
     * @param values 三轴数值数组，顺序为 [X, Y, Z]（或 [Yaw, Pitch, Roll]）
     */
    private void addEntry(LineChart chart, float time, float[] values) {
        LineData data = chart.getData();

        // 首次添加数据时初始化三条折线数据集
        if (data.getDataSetCount() == 0) {
            data.addDataSet(createSet("X", Color.RED));
            data.addDataSet(createSet("Y", Color.GREEN));
            data.addDataSet(createSet("Z", Color.BLUE));
        }

        for (int i = 0; i < 3; i++) {
            LineDataSet set = (LineDataSet) data.getDataSetByIndex(i);
            data.addEntry(new Entry(time, values[i]), i);

            // 移除超出时间窗口的旧数据点（从队头逐一检查）
            while (set.getEntryCount() > 0) {
                Entry first = set.getEntryForIndex(0);
                if (first == null || time - first.getX() <= VISIBLE_WINDOW_SECONDS) {
                    break; // 队头数据仍在窗口内，停止移除
                }
                set.removeFirst();
            }
        }

        // 通知图表数据已变更并滚动视图到最新时间点
        data.notifyDataChanged();
        chart.notifyDataSetChanged();
        chart.setVisibleXRangeMaximum(VISIBLE_WINDOW_SECONDS); // 固定 X 轴可视范围
        chart.moveViewToX(time);                                // 视图跟随最新数据点
    }

    /**
     * 创建一条折线数据集，配置颜色、线宽等外观属性。
     *
     * @param label 数据集标签（显示在图例中，如 "X"、"Y"、"Z"）
     * @param color 线条颜色（使用 {@link Color} 常量）
     * @return 配置完成的 LineDataSet 对象
     */
    private LineDataSet createSet(String label, int color) {
        LineDataSet set = new LineDataSet(null, label);
        set.setColor(color);
        set.setDrawCircles(false); // 不绘制数据点圆圈，减少绘制开销
        set.setLineWidth(2f);
        set.setDrawValues(false);  // 不在折线上显示数值标签
        return set;
    }

    /**
     * 更新加速度计折线图和数值文本。
     *
     * @param time 时间戳（秒）
     * @param x    X 轴加速度（m/s²）
     * @param y    Y 轴加速度（m/s²）
     * @param z    Z 轴加速度（m/s²）
     */
    private void updateAccChart(float time, float x, float y, float z) {
        float[] values = {x, y, z};
        textAcc.setText(String.format(Locale.US,
                "ACC\nX: %.3f\nY: %.3f\nZ: %.3f", x, y, z));
        addEntry(chartAcc, time, values);
    }

    /**
     * 更新陀螺仪折线图和数值文本。
     *
     * @param time 时间戳（秒）
     * @param x    X 轴角速度（rad/s）
     * @param y    Y 轴角速度（rad/s）
     * @param z    Z 轴角速度（rad/s）
     */
    private void updateGyroChart(float time, float x, float y, float z) {
        float[] values = {x, y, z};
        textGyro.setText(String.format(Locale.US,
                "GYRO\nX: %.3f\nY: %.3f\nZ: %.3f", x, y, z));
        addEntry(chartGyro, time, values);
    }

    /**
     * 更新磁力计折线图和数值文本。
     *
     * @param time 时间戳（秒）
     * @param x    X 轴磁场强度（μT）
     * @param y    Y 轴磁场强度（μT）
     * @param z    Z 轴磁场强度（μT）
     */
    private void updateMagChart(float time, float x, float y, float z) {
        float[] values = {x, y, z};
        textMag.setText(String.format(Locale.US,
                "MAG\nX: %.3f\nY: %.3f\nZ: %.3f", x, y, z));
        addEntry(chartMag, time, values);
    }

    /**
     * 更新姿态角折线图和数值文本。
     * <p>
     * 姿态角由 {@link OrientationEstimator}（Mahony 互补滤波器）计算得出，
     * 经 SensorService 随陀螺仪广播一同发送至此界面。
     * </p>
     *
     * @param time  时间戳（秒）
     * @param yaw   偏航角（°），绕竖直轴旋转，对应行进方向
     * @param pitch 俯仰角（°），绕横轴旋转
     * @param roll  横滚角（°），绕纵轴旋转
     */
    private void updateAttitude(float time, float yaw, float pitch, float roll) {
        // 复用 addEntry：将 Yaw/Pitch/Roll 映射到 X/Y/Z 三条折线
        float[] values = {yaw, pitch, roll};
        textAtt.setText(String.format(Locale.US,
                "ATTITUDE\nYaw: %.1f\nPitch: %.1f\nRoll: %.1f",
                yaw, pitch, roll));
        addEntry(chartAtt, time, values);
    }

    /**
     * 刷新顶部步数与步态状态文本。
     * <p>
     * 若任意传感器不可用，则显示缺失传感器的警告信息；
     * 否则根据 {@code stepDetected} 显示"步态跟踪中"或"停止检测"。
     * </p>
     *
     * @param stepCount    当前累计步数
     * @param stepDetected 本次广播是否触发了步态检测（即当前帧是否为一步的谷值触发时刻）
     */
    private void updateStepText(int stepCount, boolean stepDetected) {
        String status;
        if (!hasAccelerometer || !hasGyroscope || !hasMagnetometer) {
            // 传感器缺失时显示具体缺哪个，便于调试
            status = String.format(Locale.US,
                    "Sensors missing A:%s G:%s M:%s",
                    hasAccelerometer ? "Y" : "N",
                    hasGyroscope     ? "Y" : "N",
                    hasMagnetometer  ? "Y" : "N");
        } else {
            // stepDetected 为 true 仅在步态触发的那一帧短暂成立，下一帧即恢复 false
            status = stepDetected ? "停止检测" : "步态跟踪中";
        }
        textStep.setText(String.format(Locale.US,
                "步数: %d\n状态: %s", stepCount, status));
    }

    // ====================================================
    //  文件保存
    // ====================================================

    /**
     * 弹出文件名输入对话框，用户确认后调用 {@link #startSave(String)} 开始保存。
     * <p>
     * 文件名为空时自动使用 "default"，避免创建无名文件。
     * </p>
     */
    private void showSaveDialog() {
        EditText editText = new EditText(this);
        editText.setHint("输入文件名，例如 test1");

        new AlertDialog.Builder(this)
                .setTitle("保存传感器数据")
                .setView(editText)
                .setPositiveButton("开始", (dialog, which) -> {
                    String name = editText.getText().toString().trim();
                    if (name.isEmpty()) {
                        name = "default";
                    }
                    startSave(name);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 开始向文件保存传感器数据。
     * <p>
     * 调用前先执行 {@link #stopSave()} 确保旧文件已关闭，
     * 然后在外部存储 {@code sensor_data/} 目录下创建三个 CSV 文件
     * （{@code acc_<name>.txt}、{@code gyro_<name>.txt}、{@code mag_<name>.txt}），
     * 并写入表头行 {@code time,x,y,z}。
     * </p>
     * <p>
     * 目录或文件创建失败时静默返回，{@code isSaving} 不会被置为 {@code true}。
     * </p>
     *
     * @param name 用户输入的文件名前缀（不含路径和扩展名）
     */
    public void startSave(String name) {
        stopSave(); // 先关闭旧文件，避免旧 FileWriter 泄漏

        try {
            // 获取应用专属外部存储目录并确保 sensor_data 子目录存在
            File dir = new File(getExternalFilesDir(null), "sensor_data");
            if (!dir.exists() && !dir.mkdirs()) {
                return; // 目录创建失败，静默退出
            }

            // 创建三个传感器数据文件
            File accFile  = new File(dir, "acc_"  + name + ".txt");
            File gyroFile = new File(dir, "gyro_" + name + ".txt");
            File magFile  = new File(dir, "mag_"  + name + ".txt");

            accWriter  = new FileWriter(accFile);
            gyroWriter = new FileWriter(gyroFile);
            magWriter  = new FileWriter(magFile);

            // 写入 CSV 表头，便于后续用 Excel / pandas 直接解析
            accWriter.write("time,x,y,z\n");
            gyroWriter.write("time,x,y,z\n");
            magWriter.write("time,x,y,z\n");

            isSaving = true; // 标志置为 true 后，saveData 开始写入数据
        } catch (IOException e) {
            e.printStackTrace();
            stopSave(); // 出现异常时回滚，避免 writer 处于半初始化状态
        }
    }

    /**
     * 将一条传感器数据写入对应的文件，并在达到 {@value FLUSH_INTERVAL} 条时触发 flush。
     * <p>
     * 若 {@code isSaving} 为 {@code false} 或对应 writer 为 {@code null}，则直接返回。
     * flush 后将对应计数器归零，开始下一个写入周期。
     * </p>
     *
     * @param type 传感器类型标识字符串（"ACC" / "GYRO" / "MAG"）
     * @param time 数据时间戳（秒）
     * @param x    X 轴数值
     * @param y    Y 轴数值
     * @param z    Z 轴数值
     */
    private void saveData(String type, float time, float x, float y, float z) {
        if (!isSaving) {
            return;
        }

        try {
            // CSV 格式：时间戳,x,y,z
            String line = time + "," + x + "," + y + "," + z + "\n";

            if ("ACC".equals(type) && accWriter != null) {
                accWriter.write(line);
                pendingAccWrites++;
                flushWriterIfNeeded(accWriter, pendingAccWrites);
                if (pendingAccWrites >= FLUSH_INTERVAL) {
                    pendingAccWrites = 0; // 刷新后计数归零
                }
            } else if ("GYRO".equals(type) && gyroWriter != null) {
                gyroWriter.write(line);
                pendingGyroWrites++;
                flushWriterIfNeeded(gyroWriter, pendingGyroWrites);
                if (pendingGyroWrites >= FLUSH_INTERVAL) {
                    pendingGyroWrites = 0;
                }
            } else if ("MAG".equals(type) && magWriter != null) {
                magWriter.write(line);
                pendingMagWrites++;
                flushWriterIfNeeded(magWriter, pendingMagWrites);
                if (pendingMagWrites >= FLUSH_INTERVAL) {
                    pendingMagWrites = 0;
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /**
     * 当待刷新写入条数达到阈值时执行 flush，将 OS 缓冲区数据落盘。
     * <p>
     * 抽取为独立方法是为了让调用处逻辑更清晰，并统一处理 {@link IOException}。
     * </p>
     *
     * @param writer       需要刷新的 FileWriter
     * @param pendingWrites 当前该写入器的待 flush 条数
     * @throws IOException flush 失败时向上抛出，由 {@link #saveData} 统一捕获
     */
    private void flushWriterIfNeeded(FileWriter writer, int pendingWrites) throws IOException {
        if (pendingWrites >= FLUSH_INTERVAL) {
            writer.flush(); // 强制将 Java 缓冲区内容写入 OS 文件缓冲区
        }
    }

    /**
     * 停止保存并安全关闭所有文件写入器。
     * <p>
     * 先将 {@code isSaving} 置为 {@code false} 阻止新数据写入，
     * 再对每个 writer 执行最后一次 flush 和 close，确保缓冲中的剩余数据不丢失。
     * 关闭后将 writer 引用置为 {@code null}，防止后续误用已关闭的 writer。
     * </p>
     */
    public void stopSave() {
        isSaving = false;

        // 重置各路待写入计数器
        pendingAccWrites  = 0;
        pendingGyroWrites = 0;
        pendingMagWrites  = 0;

        // 依次关闭三个写入器（closeWriter 内部已处理 null 判断）
        closeWriter(accWriter);
        closeWriter(gyroWriter);
        closeWriter(magWriter);

        // 置空引用，避免后续 saveData 误写已关闭的 writer
        accWriter  = null;
        gyroWriter = null;
        magWriter  = null;
    }

    /**
     * 安全关闭单个 FileWriter：先 flush 再 close，忽略 {@code null} 输入。
     * <p>
     * flush 保证 Java 层缓冲区内容写入 OS；close 释放文件句柄。
     * 两步均捕获 {@link IOException} 并打印堆栈，避免关闭异常中断后续 writer 的关闭流程。
     * </p>
     *
     * @param writer 待关闭的 FileWriter，为 {@code null} 时直接返回
     */
    private void closeWriter(FileWriter writer) {
        if (writer == null) {
            return;
        }
        try {
            writer.flush(); // 最后一次刷新，确保末尾数据落盘
            writer.close();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }
}