package com.example.smartpdr;

import android.app.Service;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.IBinder;

import androidx.annotation.Nullable;

/**
 * 后台传感器采集与 PDR 算法核心服务。
 *
 * <p>本服务以 {@link #START_STICKY} 模式运行，在系统资源回收后会自动重启，
 * 确保传感器数据采集不因页面切换或短暂内存不足而中断。</p>
 *
 * <h3>职责概述</h3>
 * <ul>
 *   <li>以 {@link SensorManager#SENSOR_DELAY_GAME}（约 50 Hz）连续采集加速度计、陀螺仪、磁力计数据</li>
 *   <li>执行步态检测（峰谷检测 + 动态阈值）、自适应步长估计、Mahony 姿态解算、PDR 位置积分</li>
 *   <li>每次传感器回调后向应用内广播 {@link #ACTION_SENSOR}，携带原始数据与 PDR 推算结果</li>
 * </ul>
 *
 * <h3>控制指令（通过 startService + Intent.setAction 发送）</h3>
 * <ul>
 *   <li>{@link #ACTION_RESET_PDR}：重置所有 PDR 状态并设置新起点</li>
 *   <li>{@link #ACTION_START_PDR}：开始位置推算（传感器始终运行）</li>
 *   <li>{@link #ACTION_STOP_PDR}：暂停位置推算（传感器采集继续）</li>
 * </ul>
 */
public class SensorService extends Service implements SensorEventListener {

    // ====================================================
    //  公开 Action 常量（Activity 通过这些常量与服务通信）
    // ====================================================

    /** 重置 PDR 状态并设置新起点，Intent 需携带 "lat"、"lon"、"heightMeters" 三个 Extra */
    public static final String ACTION_RESET_PDR = "ACTION_RESET_PDR";

    /** 开始 PDR 位置推算（不重置状态，适用于暂停后继续） */
    public static final String ACTION_START_PDR = "ACTION_START_PDR";

    /** 暂停 PDR 位置推算（步态检测继续运行，但不更新位置） */
    public static final String ACTION_STOP_PDR  = "ACTION_STOP_PDR";

    /** 传感器数据广播的 Action，Activity 通过注册此 Action 的 BroadcastReceiver 接收数据 */
    public static final String ACTION_SENSOR = "SENSOR_DATA_UPDATE";

    // ====================================================
    //  步长模型常量
    // ====================================================

    /** 参考条件下的基准步长（米），对应参考身高 {@value STEP_MODEL_REF_HEIGHT} m 与参考步频 {@value STEP_MODEL_REF_FREQUENCY} Hz */
    private static final float DEFAULT_STEP_LENGTH_METERS = 0.70f;

    /** 用户身高默认值（米），输入非法时回退至此值 */
    private static final float DEFAULT_HEIGHT_METERS = 1.70f;

    /** 步长模型身高修正系数 a：身高每偏离参考值 1 m，步长修正约 0.371 m */
    private static final float STEP_MODEL_PARAM_A = 0.371f;

    /** 步长模型步频修正系数 b：步频每偏离参考值 1 Hz，步长修正约 0.227 m（在参考身高下） */
    private static final float STEP_MODEL_PARAM_B = 0.227f;

    /** 步长模型整体缩放因子 c，为经验修正值 */
    private static final float STEP_MODEL_PARAM_C = 0.98f;

    /** 步长模型标定时的参考身高（米） */
    private static final float STEP_MODEL_REF_HEIGHT = 1.75f;

    /** 步长模型标定时的参考步频（Hz） */
    private static final float STEP_MODEL_REF_FREQUENCY = 1.79f;

    // ====================================================
    //  步态检测常量
    // ====================================================

    /**
     * 相邻两步的最小时间间隔（纳秒）。
     * 对应 320 ms，即最快步频约 3.1 Hz，防止同一步内谷值被重复计数。
     */
    private static final long STEP_MIN_INTERVAL_NS = 380_000_000L;

    /** 动态阈值的下限（m/s²），防止阈值过低导致微小抖动被误识别为步态 */
    private static final float STEP_THRESHOLD_MIN = 1.20f;

    /** 动态阈值的上限（m/s²），防止阈值过高导致正常步态被漏检 */
    private static final float STEP_THRESHOLD_MAX = 2.5f;

    /**
     * 动态阈值计算的比例系数：阈值 = 窗口内振幅均值 × {@value}。
     * 取 0.43 使阈值略低于平均振幅，保证正常步态能稳定通过检测。
     */
    private static final float STEP_THRESHOLD_SCALE = 0.43f;

    /** 动态阈值滑动窗口长度，使用最近 {@value} 次步态振幅的均值更新阈值 */
    private static final int THRESHOLD_WINDOW_SIZE = 6;

    // ====================================================
    //  坐标转换与步频常量
    // ====================================================

    /** WGS-84 地球赤道半径（米），用于平面偏移量转经纬度 */
    private static final double EARTH_RADIUS_METERS = 6378137.0;

    /** 弧度转角度的换算系数（= 180 / π） */
    private static final float RAD_TO_DEG = (float) (180.0 / Math.PI);

    /** 步频合法范围下限（Hz），对应极慢步行，低于此值时钳制为该值 */
    private static final float STEP_FREQ_MIN_HZ = 0.8f;

    /** 步频合法范围上限（Hz），对应快跑，高于此值时钳制为该值 */
    private static final float STEP_FREQ_MAX_HZ = 2.9f;

    /**
     * 步频指数平滑系数 λ。
     * 新步频 = 旧步频 × (1 - λ) + 瞬时步频 × λ，
     * 取 0.45 对历史值与当前值赋予相近权重，兼顾响应速度与平稳性。
     */
    private static final float STEP_FREQ_SMOOTH = 0.45f;

    // ====================================================
    //  传感器对象
    // ====================================================

    private SensorManager sensorManager;
    private Sensor accSensor;   // 加速度计
    private Sensor gyroSensor;  // 陀螺仪
    private Sensor magSensor;   // 磁力计

    // ====================================================
    //  时间戳
    // ====================================================

    /**
     * 服务启动后第一个传感器事件的时间戳（纳秒）。
     * 用于将后续所有事件的绝对时间戳转换为相对时间（秒），便于图表显示与文件保存。
     * 初始值 -1 表示尚未记录。
     */
    private long startTimestamp = -1L;

    /**
     * 上一次陀螺仪事件的时间戳（纳秒），用于计算 Mahony 滤波器的积分步长 dt。
     * 初始值 -1 表示尚未收到陀螺仪数据。
     */
    private long lastGyroTimestamp = -1L;

    // ====================================================
    //  PDR 起点与姿态解算器
    // ====================================================

    /** PDR 起点纬度（BD09LL），Double.NaN 表示尚未设置起点 */
    private double originLat = Double.NaN;

    /** PDR 起点经度（BD09LL），Double.NaN 表示尚未设置起点 */
    private double originLon = Double.NaN;

    /** 标记是否已设置有效起点，控制 {@link #updatePdrPosition} 是否执行坐标更新 */
    private boolean hasOrigin = false;

    /** Mahony 互补滤波器实例，维护四元数姿态并输出 Yaw/Pitch/Roll */
    private OrientationEstimator orientation = new OrientationEstimator();

    // ====================================================
    //  传感器数据缓存（供跨传感器类型共享使用）
    // ====================================================

    /** 最新加速度计三轴读数缓存（m/s²），在加速度计事件到来时更新 */
    private final float[] acc     = new float[3];

    /** 最新陀螺仪三轴读数缓存（rad/s），在陀螺仪事件到来时更新 */
    private final float[] gyro    = new float[3];

    /** 最新磁力计三轴读数缓存（μT），在磁力计事件到来时更新 */
    private final float[] mag     = new float[3];

    /**
     * 低通滤波估计的重力向量缓存（m/s²）。
     * 用于从原始加速度中分离线性加速度（步态检测的输入）。
     */
    private final float[] gravity = new float[3];

    /**
     * 动态阈值滑动窗口样本数组，存储最近 {@value THRESHOLD_WINDOW_SIZE} 次步态振幅。
     * 使用环形缓冲区实现（配合 {@link #thresholdSampleIndex}）。
     */
    private final float[] thresholdSamples = new float[THRESHOLD_WINDOW_SIZE];

    // ====================================================
    //  步态检测状态变量
    // ====================================================

    /** 累计检测到的步数 */
    private int stepCount = 0;

    /** 上一次有效步态触发时的时间戳（纳秒），用于时间间隔检验，-1 表示尚未检测到第一步 */
    private long lastStepTimestamp = -1L;

    /** 上上次有效步态触发时的时间戳（纳秒），用于计算瞬时步频 */
    private long previousStepTimestamp = -1L;

    /** 滑动窗口中已填充的有效样本数，在未满 {@value THRESHOLD_WINDOW_SIZE} 时逐步增长 */
    private int thresholdSampleCount = 0;

    /** 环形缓冲区的当前写入下标，写入后自动对 {@value THRESHOLD_WINDOW_SIZE} 取模 */
    private int thresholdSampleIndex = 0;

    /**
     * 动态步态检测阈值（m/s²），初始值 1.2 f。
     * 每检测到一步后由 {@link #addThresholdSample} 基于滑动窗口均值重新计算。
     */
    private float dynamicStepThreshold = 1.2f;

    /** 上一采样时刻的加速度模值，用于计算一阶差分 ΔM */
    private float previousMagnitude = 0f;

    /** 上一采样时刻的一阶差分值（ΔM[k-1]），用于判断极值（符号翻转） */
    private float previousDiff = 0f;

    /** 最近一次检测到的峰值（极大值），在差分由正转负时记录 */
    private float lastPeakValue = 0f;

    /** 最近一次检测到的谷值（极小值），在差分由负转正时记录 */
    private float lastValleyValue = 0f;

    /** 标记是否已获得第一个有效模值，首帧无法计算差分，需跳过 */
    private boolean hasPreviousMagnitude = false;

    // ====================================================
    //  步长与步频
    // ====================================================

    /** 当前估计步长（米），由 {@link #estimateStepLength} 结合身高与步频实时计算 */
    private float stepLengthMeters = DEFAULT_STEP_LENGTH_METERS;

    /** 用户输入的身高（米），用于步长模型的身高修正项 */
    private float userHeightMeters = DEFAULT_HEIGHT_METERS;

    /**
     * 当前平滑后的步频（Hz），由指数平滑滤波器维护。
     * 初始值 0 表示尚未积累足够步态数据，此时步长仅由身高决定。
     */
    private float stepFrequencyHz = 0f;

    // ====================================================
    //  PDR 位置状态
    // ====================================================

    /** 相对起点的东向偏移量（米），正值表示向东 */
    private double pdrX = 0d;

    /** 相对起点的北向偏移量（米），正值表示向北 */
    private double pdrY = 0d;

    /** 当前推算位置的纬度（BD09LL），未设置起点时为 Double.NaN */
    private double currentLat = Double.NaN;

    /** 当前推算位置的经度（BD09LL），未设置起点时为 Double.NaN */
    private double currentLon = Double.NaN;

    // ====================================================
    //  航向角状态
    // ====================================================

    /**
     * 标记陀螺仪积分偏航角是否已完成初始化。
     * 首次成功计算磁偏航角后置为 true，之后 {@link #resolveHeadingForStep}
     * 将优先使用积分偏航角而非 Mahony 滤波器的 yaw 输出。
     */
    private boolean headingInitialized = false;

    /**
     * 陀螺仪积分偏航角（度，归一化至 (-180°, 180°]）。
     * 由 {@link #updateIntegratedYaw} 在每次陀螺仪事件后更新，
     * 考虑了手机 Roll/Pitch 姿态对竖直轴投影的影响。
     */
    private float integratedYawDeg = 0f;

    /**
     * 由加速度计与磁力计联合计算的绝对偏航角（度），
     * 仅用于 {@link #headingInitialized} 首次置位，后续不再参与 PDR 位置计算。
     */
    private float magneticYawDeg = 0f;

    /** PDR 推算是否处于运行状态，由 {@link #onStartCommand} 中的 Action 控制 */
    private boolean isPdrRunning = false;

    // ====================================================
    //  生命周期
    // ====================================================

    /**
     * 服务创建时获取 SensorManager 并注册三个传感器监听器。
     * <p>
     * 若设备不支持某传感器，{@link SensorManager#getDefaultSensor} 返回 {@code null}，
     * {@link #registerSensor} 会跳过注册，对应功能降级处理（步态检测、姿态解算可能失效）。
     * </p>
     */
    @Override
    public void onCreate() {
        super.onCreate();

        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensorManager == null) {
            stopSelf(); // 系统不支持传感器服务，终止自身
            return;
        }

        // 获取三个传感器，设备不支持时返回 null（后续 registerSensor 会跳过）
        accSensor  = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        magSensor  = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);

        registerSensor(accSensor);
        registerSensor(gyroSensor);
        registerSensor(magSensor);

        // 广播初始状态，通知 Activity 传感器可用性
        broadcastServiceStatus();
    }

    /**
     * 处理来自 Activity 的控制指令。
     *
     * <ul>
     *   <li>{@link #ACTION_RESET_PDR}：解析起点坐标与身高，调用 {@link #resetPdrState} 全量重置</li>
     *   <li>{@link #ACTION_START_PDR}：将 {@code isPdrRunning} 置为 true，开始在步态触发时更新位置</li>
     *   <li>{@link #ACTION_STOP_PDR}：将 {@code isPdrRunning} 置为 false，步态检测继续但不更新位置</li>
     * </ul>
     *
     * <p>返回 {@link #START_STICKY}，确保服务被系统杀死后自动重启，
     * 重启时 intent 为 null（需在方法内判空）。</p>
     *
     * @param intent  携带 Action 和参数的控制 Intent，服务重启时可能为 null
     * @param flags   启动标志
     * @param startId 本次启动的唯一 ID
     * @return {@link #START_STICKY}
     */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_RESET_PDR.equals(action)) {
                double lat           = intent.getDoubleExtra("lat", Double.NaN);
                double lon           = intent.getDoubleExtra("lon", Double.NaN);
                float  heightMeters  = intent.getFloatExtra("heightMeters", DEFAULT_HEIGHT_METERS);
                resetPdrState(lat, lon, heightMeters);
                isPdrRunning = true;
                broadcastServiceStatus();
            } else if (ACTION_START_PDR.equals(action)) {
                isPdrRunning = true;
                broadcastServiceStatus();
            } else if (ACTION_STOP_PDR.equals(action)) {
                isPdrRunning = false;
                broadcastServiceStatus();
            }
        }
        return START_STICKY;
    }

    /**
     * 服务销毁时注销所有传感器监听器，释放系统资源。
     */
    @Override
    public void onDestroy() {
        super.onDestroy();
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
        }
    }

    /**
     * 本服务不支持绑定模式，返回 null。
     */
    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ====================================================
    //  传感器注册与初始化
    // ====================================================

    /**
     * 以 {@link SensorManager#SENSOR_DELAY_GAME}（约 20 ms/次，50 Hz）注册单个传感器。
     * <p>
     * SENSOR_DELAY_GAME 在游戏级延迟与电量消耗间取得平衡，适合 PDR 所需的实时姿态解算。
     * 传入 null 时直接返回，实现传感器缺失的优雅降级。
     * </p>
     *
     * @param sensor 待注册的传感器对象，为 null 时跳过
     */
    private void registerSensor(Sensor sensor) {
        if (sensor == null || sensorManager == null) {
            return;
        }
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
    }

    /**
     * 重置所有 PDR 相关状态，以新的起点坐标和身高重新初始化。
     * <p>
     * 重置范围包括：时间戳、步态检测状态、动态阈值、步长步频、
     * PDR 平面坐标、地理坐标、航向角、传感器缓存、四元数姿态解算器。
     * </p>
     *
     * @param lat         起点纬度（BD09LL），NaN 表示无起点
     * @param lon         起点经度（BD09LL），NaN 表示无起点
     * @param heightMeters 用户身高（米），经 {@link #sanitizeHeight} 校验后使用
     */
    private void resetPdrState(double lat, double lon, float heightMeters) {
        // 重置时间戳，下一个传感器事件将成为新的起始参考点
        startTimestamp        = -1L;
        lastGyroTimestamp     = -1L;
        lastStepTimestamp     = -1L;
        previousStepTimestamp = -1L;

        // 重置步态检测状态
        stepCount             = 0;
        thresholdSampleCount  = 0;
        thresholdSampleIndex  = 0;
        dynamicStepThreshold  = 1.2f; // 恢复默认初始阈值
        previousMagnitude     = 0f;
        previousDiff          = 0f;
        lastPeakValue         = 0f;
        lastValleyValue       = 0f;
        hasPreviousMagnitude  = false;

        // 重置 PDR 平面坐标与地理坐标
        pdrX       = 0d;
        pdrY       = 0d;
        currentLat = Double.NaN;
        currentLon = Double.NaN;

        // 重置航向角（磁偏航角初始化状态也一并清除）
        headingInitialized = false;
        integratedYawDeg   = 0f;
        magneticYawDeg     = 0f;

        // 校验并更新身高，重新估算初始步长（此时步频为 0，仅由身高决定步长）
        userHeightMeters  = sanitizeHeight(heightMeters);
        stepFrequencyHz   = 0f;
        stepLengthMeters  = estimateStepLength(userHeightMeters, stepFrequencyHz);

        // 清空传感器缓存，避免旧数据污染重置后的首次计算
        acc[0] = acc[1] = acc[2] = 0f;
        gyro[0] = gyro[1] = gyro[2] = 0f;
        mag[0] = mag[1] = mag[2] = 0f;
        gravity[0] = gravity[1] = gravity[2] = 0f;

        // 重新创建姿态解算器，使四元数恢复初始单位状态 q = [1, 0, 0, 0]
        orientation = new OrientationEstimator();

        // 设置起点：经纬度均有效时记录为原点，否则无起点模式运行
        hasOrigin = !Double.isNaN(lat) && !Double.isNaN(lon);
        if (hasOrigin) {
            originLat  = lat;
            originLon  = lon;
            currentLat = lat; // 初始当前位置 = 起点
            currentLon = lon;
        } else {
            originLat = Double.NaN;
            originLon = Double.NaN;
        }
    }

    /**
     * 校验身高合法性，超出 [1.2, 2.2] m 范围时返回默认身高。
     *
     * @param heightMeters 待校验的身高（米）
     * @return 合法身高值
     */
    private float sanitizeHeight(float heightMeters) {
        if (heightMeters < 1.2f || heightMeters > 2.2f) {
            return DEFAULT_HEIGHT_METERS;
        }
        return heightMeters;
    }

    // ====================================================
    //  传感器回调入口
    // ====================================================

    /**
     * 传感器数据到达时的核心回调，每次传感器事件均触发一次。
     *
     * <p>处理流程：</p>
     * <ol>
     *   <li>记录首帧时间戳，计算相对时间</li>
     *   <li>更新对应传感器的本地缓存（{@link #updateSensorCache}）</li>
     *   <li>构造广播 Intent，填入公共字段</li>
     *   <li>若为加速度计且 PDR 运行中，执行步态检测并在步态触发时更新位置</li>
     *   <li>若为陀螺仪，驱动 Mahony 滤波器并更新积分偏航角</li>
     *   <li>广播 Intent</li>
     * </ol>
     *
     * @param event 传感器事件，包含类型、时间戳和三轴数值
     */
    @Override
    public void onSensorChanged(SensorEvent event) {
        // 记录首帧时间戳，用于将绝对纳秒时间戳转换为相对秒数
        if (startTimestamp < 0) {
            startTimestamp = event.timestamp;
        }

        // 计算相对时间（秒），精度为纳秒级
        double time = (event.timestamp - startTimestamp) * 1e-9;
        float x = event.values[0];
        float y = event.values[1];
        float z = event.values[2];

        int sensorType = event.sensor.getType();

        // 更新本地传感器缓存，供跨传感器算法（Mahony、磁偏航角计算）使用
        updateSensorCache(sensorType, x, y, z);

        // 构造广播 Intent，设置包名防止应用外拦截
        Intent intent = new Intent(ACTION_SENSOR);
        intent.setPackage(getPackageName());
        intent.putExtra("type",        sensorType);
        intent.putExtra("time",        time);
        intent.putExtra("x",           x);
        intent.putExtra("y",           y);
        intent.putExtra("z",           z);
        intent.putExtra("hasOrigin",   hasOrigin);
        intent.putExtra("stepCount",   stepCount);
        intent.putExtra("isPdrRunning", isPdrRunning);

        // 有起点时才附加当前地理坐标（无起点时 currentLat/Lon 为 NaN，Activity 端会过滤）
        if (hasOrigin) {
            intent.putExtra("originLat",  originLat);
            intent.putExtra("originLon",  originLon);
            intent.putExtra("currentLat", currentLat);
            intent.putExtra("currentLon", currentLon);
        }

        // === 加速度计：步态检测 + PDR 位置更新 ===
        if (sensorType == Sensor.TYPE_ACCELEROMETER && isPdrRunning) {
            boolean stepDetected = detectStep(event.timestamp);
            intent.putExtra("stepDetected", stepDetected);
            intent.putExtra("stepCount",    stepCount); // 步态触发后步数已+1，覆盖上方旧值

            if (stepDetected) {
                updateStepModel(event.timestamp); // 更新步频与步长估计
                float headingForStep = resolveHeadingForStep(); // 取当前最优航向角
                updatePdrPosition(headingForStep);              // 推算新位置

                // 将本次步态触发的 PDR 更新数据附加到广播
                intent.putExtra("hasPdrUpdate",   true);
                intent.putExtra("pdrX",           pdrX);
                intent.putExtra("pdrY",           pdrY);
                intent.putExtra("stepLength",     stepLengthMeters);
                intent.putExtra("stepFrequency",  stepFrequencyHz);
                intent.putExtra("headingDeg",     headingForStep);
                if (hasOrigin) {
                    // 更新后的经纬度覆盖广播中已写入的旧坐标
                    intent.putExtra("currentLat", currentLat);
                    intent.putExtra("currentLon", currentLon);
                }
            }
        }

        // === 陀螺仪：驱动姿态解算，并将 Yaw/Pitch/Roll 附加到广播 ===
        if (sensorType == Sensor.TYPE_GYROSCOPE) {
            pushOrientation(event, intent);
        }

        sendBroadcast(intent);
    }

    /** 传感器精度变化回调，本系统不使用，保留空实现满足接口要求 */
    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    // ====================================================
    //  传感器缓存与状态广播
    // ====================================================

    /**
     * 将最新传感器数值写入本地缓存数组，并在加速度计或磁力计更新时
     * 触发一次磁偏航角计算（两者同时有效时才能求解旋转矩阵）。
     *
     * @param sensorType 传感器类型（{@link Sensor#TYPE_ACCELEROMETER} 等）
     * @param x          X 轴数值
     * @param y          Y 轴数值
     * @param z          Z 轴数值
     */
    private void updateSensorCache(int sensorType, float x, float y, float z) {
        switch (sensorType) {
            case Sensor.TYPE_ACCELEROMETER:
                acc[0] = x; acc[1] = y; acc[2] = z;
                updateAbsoluteYawFromSensors(); // 加速度计更新后尝试计算绝对偏航角
                break;
            case Sensor.TYPE_GYROSCOPE:
                gyro[0] = x; gyro[1] = y; gyro[2] = z;
                // 陀螺仪缓存仅更新，不触发偏航角计算（需等陀螺仪事件中调用 pushOrientation）
                break;
            case Sensor.TYPE_MAGNETIC_FIELD:
                mag[0] = x; mag[1] = y; mag[2] = z;
                updateAbsoluteYawFromSensors(); // 磁力计更新后同样尝试计算绝对偏航角
                break;
            default:
                break;
        }
    }

    /**
     * 向应用内广播服务状态（type = -1），通知 Activity 当前 PDR 运行状态与传感器可用性。
     * <p>
     * 在服务启动、PDR 开始/停止/重置时调用，Activity 端通过 type == -1 区分此类广播。
     * </p>
     */
    private void broadcastServiceStatus() {
        Intent intent = new Intent(ACTION_SENSOR);
        intent.setPackage(getPackageName());
        intent.putExtra("type",            -1); // -1 表示服务状态广播，非传感器数据
        intent.putExtra("isPdrRunning",    isPdrRunning);
        intent.putExtra("hasAccelerometer", accSensor  != null);
        intent.putExtra("hasGyroscope",     gyroSensor != null);
        intent.putExtra("hasMagnetometer",  magSensor  != null);
        sendBroadcast(intent);
    }

    // ====================================================
    //  步态检测
    // ====================================================

    /**
     * 执行一次步态检测，基于加速度模值的峰谷检测算法。
     *
     * <h3>算法步骤</h3>
     * <ol>
     *   <li><b>重力分离</b>：指数低通滤波（α = 0.8）估计重力向量，得到线性加速度</li>
     *   <li><b>模值计算</b>：计算线性加速度三轴模值 M[k]，消除手机朝向影响</li>
     *   <li><b>差分</b>：ΔM[k] = M[k] - M[k-1]，通过符号翻转检测极值</li>
     *   <li><b>峰值检测</b>：ΔM 由正转负 → 记录峰值 P</li>
     *   <li><b>谷值检测</b>：ΔM 由负转正 → 记录谷值 V，计算振幅 A = P - V</li>
     *   <li><b>步态判定</b>：A 超过动态阈值且距上步时间 &gt; 320 ms → 计为一步</li>
     *   <li><b>阈值更新</b>：{@link #addThresholdSample} 基于滑动窗口均值更新动态阈值</li>
     * </ol>
     *
     * @param timestamp 当前加速度计事件的时间戳（纳秒），用于时间间隔检验
     * @return {@code true} 表示本帧检测到一步，{@code false} 表示未触发
     */
    private boolean detectStep(long timestamp) {
        // 步骤1：指数低通滤波分离重力，α = 0.8
        final float alpha = 0.8f;
        gravity[0] = alpha * gravity[0] + (1f - alpha) * acc[0];
        gravity[1] = alpha * gravity[1] + (1f - alpha) * acc[1];
        gravity[2] = alpha * gravity[2] + (1f - alpha) * acc[2];

        // 步骤2：计算线性加速度（去重力后）的模值
        float linearX = acc[0] - gravity[0];
        float linearY = acc[1] - gravity[1];
        float linearZ = acc[2] - gravity[2];
        float magnitude = (float) Math.sqrt(
                linearX * linearX + linearY * linearY + linearZ * linearZ);

        // 步骤3：首帧无法计算差分，记录初值后返回
        if (!hasPreviousMagnitude) {
            previousMagnitude    = magnitude;
            hasPreviousMagnitude = true;
            return false;
        }

        float diff         = magnitude - previousMagnitude; // ΔM[k]
        boolean stepDetected = false;

        // 步骤4：差分由正转负 → 上一帧为峰值
        if (previousDiff > 0f && diff <= 0f) {
            lastPeakValue = previousMagnitude;

            // 步骤5：差分由负转正 → 上一帧为谷值，尝试判定步态
        } else if (previousDiff < 0f && diff >= 0f) {
            lastValleyValue = previousMagnitude;
            float amplitude = lastPeakValue - lastValleyValue; // 振幅 A = P - V

            if (isValidStepAmplitude(amplitude, timestamp)) {
                stepCount++;
                previousStepTimestamp = lastStepTimestamp; // 保存上步时间戳，用于计算步频
                lastStepTimestamp     = timestamp;
                addThresholdSample(amplitude); // 步骤7：更新动态阈值
                stepDetected = true;
            }
        }

        // 更新状态，供下一帧使用
        previousMagnitude = magnitude;
        previousDiff      = diff;
        return stepDetected;
    }

    /**
     * 验证步态振幅和时间间隔是否满足有效步态的双重条件。
     *
     * @param amplitude 本次峰谷振幅（m/s²）
     * @param timestamp 当前时间戳（纳秒）
     * @return 振幅超过动态阈值 且 距上步时间超过 {@value STEP_MIN_INTERVAL_NS} ns 时返回 {@code true}
     */
    private boolean isValidStepAmplitude(float amplitude, long timestamp) {
        if (amplitude < dynamicStepThreshold) {
            return false; // 振幅不足，可能是手部晃动等非步行动作
        }
        // 首步（lastStepTimestamp < 0）直接通过时间检验；后续步需满足最小间隔
        return lastStepTimestamp < 0 || timestamp - lastStepTimestamp > STEP_MIN_INTERVAL_NS;
    }

    /**
     * 将本次步态振幅加入滑动窗口，并重新计算动态阈值。
     * <p>
     * 使用环形缓冲区（数组 + 取模索引）实现定长滑动窗口，无需移动元素。
     * 阈值 = 窗口内振幅均值 × {@value STEP_THRESHOLD_SCALE}，
     * 并钳制到 [{@value STEP_THRESHOLD_MIN}, {@value STEP_THRESHOLD_MAX}]。
     * </p>
     *
     * @param amplitude 本次有效步态的峰谷振幅（m/s²）
     */
    private void addThresholdSample(float amplitude) {
        // 写入环形缓冲区
        thresholdSamples[thresholdSampleIndex] = amplitude;
        thresholdSampleIndex = (thresholdSampleIndex + 1) % THRESHOLD_WINDOW_SIZE;
        if (thresholdSampleCount < THRESHOLD_WINDOW_SIZE) {
            thresholdSampleCount++; // 窗口未填满时逐步扩大有效样本数
        }

        // 计算窗口内振幅均值
        float sum = 0f;
        for (int i = 0; i < thresholdSampleCount; i++) {
            sum += thresholdSamples[i];
        }
        float averageAmplitude = sum / thresholdSampleCount;

        // 按比例设置新阈值，并钳制到合法范围
        float nextThreshold = averageAmplitude * STEP_THRESHOLD_SCALE;
        if (nextThreshold < STEP_THRESHOLD_MIN) {
            dynamicStepThreshold = STEP_THRESHOLD_MIN;
        } else if (nextThreshold > STEP_THRESHOLD_MAX) {
            dynamicStepThreshold = STEP_THRESHOLD_MAX;
        } else {
            dynamicStepThreshold = nextThreshold;
        }
    }

    // ====================================================
    //  步长与步频估计
    // ====================================================

    /**
     * 在步态触发时更新步频估计值，并据此重新估算步长。
     * <p>
     * 瞬时步频 = 1 / 本步时间间隔（秒），经 [{@value STEP_FREQ_MIN_HZ}, {@value STEP_FREQ_MAX_HZ}] 钳制后，
     * 用指数平滑滤波器（λ = {@value STEP_FREQ_SMOOTH}）更新平滑步频。
     * 首步（previousStepTimestamp ≤ 0）无法计算间隔，跳过步频更新，步长仍由身高单独决定。
     * </p>
     *
     * @param stepTimestampNs 本次步态触发的时间戳（纳秒）
     */
    private void updateStepModel(long stepTimestampNs) {
        if (previousStepTimestamp > 0L) {
            float intervalSeconds = (stepTimestampNs - previousStepTimestamp) * 1e-9f;
            if (intervalSeconds > 0f) {
                // 计算瞬时步频并钳制到生理合理范围
                float instantFrequency = 1f / intervalSeconds;
                if (instantFrequency < STEP_FREQ_MIN_HZ) {
                    instantFrequency = STEP_FREQ_MIN_HZ;
                } else if (instantFrequency > STEP_FREQ_MAX_HZ) {
                    instantFrequency = STEP_FREQ_MAX_HZ;
                }

                // 指数平滑更新步频（首步直接赋值，后续平滑）
                if (stepFrequencyHz <= 0f) {
                    stepFrequencyHz = instantFrequency;
                } else {
                    stepFrequencyHz = stepFrequencyHz * (1f - STEP_FREQ_SMOOTH)
                            + instantFrequency * STEP_FREQ_SMOOTH;
                }
            }
        }
        // 用更新后的步频重新估算步长
        stepLengthMeters = estimateStepLength(userHeightMeters, stepFrequencyHz);
    }

    /**
     * 根据身高与步频估算步长，实现自适应步长模型。
     *
     * <p>当步频尚未初始化（stepFrequencyHz ≤ 0）时，仅使用身高修正：</p>
     * <pre>L = L₀ + a × (H - H_ref)</pre>
     *
     * <p>步频有效后，完整模型为：</p>
     * <pre>L = [L₀ + a × (H - H_ref) + b × (f - f_ref) × H/H_ref] × c</pre>
     *
     * <p>最终钳制到 [0.35, 1.00] m 的物理合理范围。</p>
     *
     * @param heightMeters    用户身高（米）
     * @param stepFrequencyHz 当前平滑步频（Hz），≤ 0 时退化为仅身高修正
     * @return 估算步长（米）
     */
    private float estimateStepLength(float heightMeters, float stepFrequencyHz) {
        if (stepFrequencyHz <= 0f) {
            // 步频尚未积累，退化为仅身高修正的简化模型
            return DEFAULT_STEP_LENGTH_METERS
                    + STEP_MODEL_PARAM_A * (heightMeters - STEP_MODEL_REF_HEIGHT);
        }

        // 完整线性回归模型
        float estimated = (DEFAULT_STEP_LENGTH_METERS
                + STEP_MODEL_PARAM_A * (heightMeters - STEP_MODEL_REF_HEIGHT)
                + STEP_MODEL_PARAM_B * (stepFrequencyHz - STEP_MODEL_REF_FREQUENCY)
                * heightMeters / STEP_MODEL_REF_HEIGHT)
                * STEP_MODEL_PARAM_C;

        // 钳制到物理合理范围
        if (estimated < 0.35f) return 0.35f;
        if (estimated > 0.85f) return 0.85f;
        return estimated;
    }

    // ====================================================
    //  航向角估计
    // ====================================================

    /**
     * 为本次步态触发选取最优航向角。
     * <p>
     * 优先级：磁偏航角完成初始化后，优先使用陀螺仪积分偏航角（漂移小、响应快）；
     * 初始化前退化使用 Mahony 滤波器输出的 Yaw（可能受磁场影响较大）。
     * 取负号是因为 Android 坐标系与导航坐标系的 Yaw 方向定义相反。
     * </p>
     *
     * @return 归一化至 (-180°, 180°] 的航向角（度）
     */
    private float resolveHeadingForStep() {
        if (!headingInitialized) {
            // 尚未获得磁偏航角初始值，使用 Mahony 输出的 yaw（取负以匹配导航坐标系）
            return normalizeAngleDeg(-orientation.yaw);
        }
        // 已初始化，使用陀螺仪积分偏航角
        return normalizeAngleDeg(-integratedYawDeg);
    }

    /**
     * 由加速度计与磁力计联合计算绝对偏航角，并在首次成功时初始化陀螺仪积分偏航角。
     * <p>
     * 调用 Android 系统 {@link SensorManager#getRotationMatrix} 求旋转矩阵，
     * 再由 {@link SensorManager#getOrientation} 提取偏航角（orientationAngles[0]）。
     * 磁场干扰较大时 getRotationMatrix 可能返回 false，此时跳过更新。
     * </p>
     */
    private void updateAbsoluteYawFromSensors() {
        float[] rotationMatrix   = new float[9];
        // 传入 null 作为倾斜补偿矩阵，表示不需要单独的倾斜矩阵
        if (!SensorManager.getRotationMatrix(rotationMatrix, null, acc, mag)) {
            return; // 加速度计或磁力计数据不足以求解旋转矩阵，跳过
        }

        float[] orientationAngles = new float[3];
        SensorManager.getOrientation(rotationMatrix, orientationAngles);
        // orientationAngles[0] 为绕 Z 轴（天向）旋转的偏航角（弧度），转换为度并归一化
        magneticYawDeg = normalizeAngleDeg((float) Math.toDegrees(orientationAngles[0]));

        // 仅在首次成功时初始化积分偏航角，后续依赖陀螺仪积分更新
        if (!headingInitialized) {
            integratedYawDeg   = magneticYawDeg;
            headingInitialized = true;
        }
    }

    // ====================================================
    //  姿态解算（Mahony 互补滤波 + 偏航积分）
    // ====================================================

    /**
     * 驱动 Mahony 互补滤波器更新四元数姿态，并将欧拉角附加到广播 Intent。
     * <p>
     * 仅在已有前一帧陀螺仪时间戳（{@code lastGyroTimestamp > 0}）时执行，
     * 防止第一帧 dt 计算出现异常大值。
     * </p>
     *
     * @param event  当前陀螺仪传感器事件
     * @param intent 当前帧的广播 Intent，成功解算后追加 yaw/pitch/roll 和 hasAttitude=true
     */
    private void pushOrientation(SensorEvent event, Intent intent) {
        if (lastGyroTimestamp > 0) {
            float dt = (event.timestamp - lastGyroTimestamp) * 1e-9f; // 两帧时间间隔（秒）
            if (dt > 0f) {
                // 调用 Mahony 滤波器更新四元数，输入：陀螺仪、加速度计缓存、磁力计缓存
                orientation.update(
                        gyro[0], gyro[1], gyro[2],
                        acc[0],  acc[1],  acc[2],
                        mag[0],  mag[1],  mag[2],
                        dt
                );
                // 同步更新陀螺仪积分偏航角（考虑姿态投影）
                updateIntegratedYaw(dt);

                // 将本帧姿态角附加到广播，DataActivity 用于姿态折线图显示
                intent.putExtra("yaw",        orientation.yaw);
                intent.putExtra("pitch",      orientation.pitch);
                intent.putExtra("roll",       orientation.roll);
                intent.putExtra("hasAttitude", true);
            }
        }
        lastGyroTimestamp = event.timestamp; // 更新时间戳，供下帧计算 dt
    }

    /**
     * 基于陀螺仪三轴角速度更新积分偏航角，考虑当前 Roll/Pitch 姿态对竖直轴的投影。
     *
     * <p>将机体坐标系角速度投影到世界坐标系竖直轴（天向）的偏航分量：</p>
     * <pre>ωD = -sinθ·ωx + sinφ·cosθ·ωy + cosφ·cosθ·ωz</pre>
     * <p>其中 θ 为俯仰角（Pitch），φ 为横滚角（Roll），均由 Mahony 滤波器提供。</p>
     *
     * <p>若航向角尚未初始化（{@link #headingInitialized} = false），跳过积分，
     * 避免在磁偏航角初值未知时产生无意义的偏航漂移。</p>
     *
     * @param dt 距上次陀螺仪事件的时间间隔（秒）
     */
    private void updateIntegratedYaw(float dt) {
        if (!headingInitialized) {
            return; // 尚未获得初始方向，不进行积分
        }

        double rollRad  = Math.toRadians(orientation.roll);
        double pitchRad = Math.toRadians(orientation.pitch);
        double ctheta   = Math.cos(pitchRad); // cosθ
        double stheta   = Math.sin(pitchRad); // sinθ
        double sr       = Math.sin(rollRad);  // sinφ
        double cr       = Math.cos(rollRad);  // cosφ

        // 将机体角速度投影到世界竖直轴，得到偏航角速率 ωD（rad/s）
        double omegaD = -stheta * gyro[0]
                +  sr * ctheta * gyro[1]
                +  cr * ctheta * gyro[2];

        // 积分并归一化
        integratedYawDeg = normalizeAngleDeg(
                integratedYawDeg + (float) (omegaD * dt * RAD_TO_DEG));
    }

    // ====================================================
    //  PDR 位置积分
    // ====================================================

    /**
     * 根据当前航向角和步长更新 PDR 平面坐标，并转换为地理坐标。
     *
     * <h3>平面积分（东北坐标系）</h3>
     * <pre>
     * x[k] = x[k-1] + L × sin(ψ)   // 东向分量
     * y[k] = y[k-1] + L × cos(ψ)   // 北向分量
     * </pre>
     *
     * <h3>坐标转换（小角度近似）</h3>
     * <pre>
     * Δφ = toDegrees(y / Re)
     * Δλ = toDegrees(x / (Re × cos(φ₀)))
     * </pre>
     * <p>其中 {@code cos(φ₀)} 为纬度修正因子，防止高纬度地区经度偏移被低估。</p>
     *
     * @param headingDeg 当前行进方向角（度，正北为 0°，顺时针为正）
     */
    private void updatePdrPosition(float headingDeg) {
        if (!hasOrigin) {
            return; // 无起点时无法进行绝对坐标计算
        }

        double headingRad = Math.toRadians(headingDeg);

        // 更新平面偏移量（东北坐标系）
        pdrX += stepLengthMeters * Math.sin(headingRad); // 东向偏移
        pdrY += stepLengthMeters * Math.cos(headingRad); // 北向偏移

        // 将平面偏移量转换为经纬度增量（小范围线性近似）
        double latOffset = Math.toDegrees(pdrY / EARTH_RADIUS_METERS);

        // 经度方向需要纬度余弦修正：在纬度 φ₀ 处，1° 经度对应的弧长为 Re × cos(φ₀) × π/180
        double lonScale = Math.cos(Math.toRadians(originLat));
        if (Math.abs(lonScale) < 1e-6) {
            lonScale = 1e-6; // 防止极点附近 cos(90°) ≈ 0 导致除零
        }
        double lonOffset = Math.toDegrees(pdrX / (EARTH_RADIUS_METERS * lonScale));

        // 更新当前地理坐标
        currentLat = originLat + latOffset;
        currentLon = originLon + lonOffset;
    }

    // ====================================================
    //  工具方法
    // ====================================================

    /**
     * 将任意角度值归一化至 (-180°, 180°]。
     * <p>
     * 陀螺仪积分偏航角在长时间运行后会超出 ±180° 范围，
     * 此方法通过循环加减 360° 将其拉回到标准范围，避免数值溢出影响三角函数计算。
     * </p>
     *
     * @param angle 待归一化的角度值（度），可为任意实数
     * @return 归一化后的角度值，范围 (-180°, 180°]
     */
    private float normalizeAngleDeg(float angle) {
        float normalized = angle;
        while (normalized <= -180f) normalized += 360f;
        while (normalized >   180f) normalized -= 360f;
        return normalized;
    }
}
