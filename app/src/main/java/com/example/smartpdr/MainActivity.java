package com.example.smartpdr;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.baidu.location.BDAbstractLocationListener;
import com.baidu.location.BDLocation;
import com.baidu.location.LocationClient;
import com.baidu.location.LocationClientOption;
import com.baidu.mapapi.CoordType;
import com.baidu.mapapi.SDKInitializer;
import com.baidu.mapapi.map.BaiduMap;
import com.baidu.mapapi.map.MapStatusUpdateFactory;
import com.baidu.mapapi.map.MapView;
import com.baidu.mapapi.map.MyLocationConfiguration;
import com.baidu.mapapi.map.MyLocationData;
import com.baidu.mapapi.map.Overlay;
import com.baidu.mapapi.map.PolylineOptions;
import com.baidu.mapapi.model.LatLng;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 主界面 Activity，负责：
 * <ul>
 *   <li>百度地图的加载与 PDR 轨迹的实时绘制</li>
 *   <li>通过 BroadcastReceiver 接收 {@link SensorService} 推送的 PDR 更新数据</li>
 *   <li>提供 GPS 自动定位与地图长按手动选点两种起点设置方式</li>
 *   <li>控制 SensorService 的启动、停止与重置</li>
 * </ul>
 */
public class MainActivity extends AppCompatActivity {

    /** 申请定位权限的请求码，用于 onRequestPermissionsResult 回调中区分请求来源 */
    private static final int REQUEST_LOCATION_PERMISSION = 1;

    /** 用户身高默认值（米），当输入无效时回退至此值 */
    private static final float DEFAULT_HEIGHT_METERS = 1.70f;

    // -------- 界面控件 --------
    private Button btnLocate;       // "定位 / 设置身高" 按钮
    private Button btnStart;        // "开始 PDR" 按钮
    private Button btnStop;         // "停止 PDR" 按钮
    private Button btnReset;        // "重置 PDR" 按钮
    private MapView mMapView;       // 百度地图控件
    private BaiduMap mBaiduMap;     // 地图操作对象
    private LocationClient mLocationClient; // 百度定位客户端
    private TextView textPdrStatus; // 顶部 PDR 状态信息面板

    // -------- 状态变量 --------
    /** 接收 SensorService 广播的 Receiver，在 onResume/onPause 中动态注册/注销 */
    private BroadcastReceiver pdrReceiver;

    /** 标记 BroadcastReceiver 是否已注册，防止重复注册或重复注销 */
    private boolean receiverRegistered = false;

    /** 首次 GPS 定位成功标志，用于第一次定位后自动缩放地图到当前位置 */
    private boolean firstFix = true;

    /** PDR 推算是否正在运行 */
    private boolean isPdrRunning = false;

    /** 用户输入的身高（米），传入 SensorService 用于步长估计 */
    private float userHeightMeters = DEFAULT_HEIGHT_METERS;

    /** 起点设置方式描述字符串，显示在状态面板中（"自动定位" 或 "手动定位"） */
    private String startMode = "Not set";

    /** PDR 起点的地理坐标，重置 PDR 时重复使用 */
    private LatLng currentStartPoint;

    /** 缓存最新一次广播中的步数，页面刷新时复用 */
    private int latestStepCount = 0;

    /** 缓存最新一次广播中的航向角（度），页面刷新时复用 */
    private float latestHeadingDeg = 0f;

    // -------- 轨迹相关 --------
    /** 存储所有 PDR 推算轨迹点，按时间顺序追加 */
    private final List<LatLng> pdrTrackPoints = new ArrayList<>();

    /** 当前绘制在地图上的轨迹覆盖物，重绘前需先移除旧覆盖物 */
    private Overlay pdrTrackOverlay;

    // ====================================================
    //  生命周期
    // ====================================================

    @SuppressLint("MissingInflatedId")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 百度地图 SDK 要求在 setContentView 之前完成初始化，顺序不可颠倒
        SDKInitializer.setAgreePrivacy(getApplicationContext(), true);
        LocationClient.setAgreePrivacy(true);
        SDKInitializer.initialize(getApplicationContext());
        // 使用百度坐标系 BD09LL，与定位结果保持一致
        SDKInitializer.setCoordType(CoordType.BD09LL);

        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);

        // 适配系统状态栏/导航栏，避免内容被遮挡
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        // 绑定布局控件
        btnLocate = findViewById(R.id.button);
        btnStart  = findViewById(R.id.btnStartPdr);
        btnStop   = findViewById(R.id.btnStopPdr);
        btnReset  = findViewById(R.id.btnResetPdr);
        mMapView  = findViewById(R.id.mapView);
        textPdrStatus = findViewById(R.id.textPdrStatus);

        // 获取地图操作对象并启用"我的位置"图层
        mBaiduMap = mMapView.getMap();
        mBaiduMap.setMyLocationEnabled(true);
        mBaiduMap.setMyLocationConfiguration(
                new MyLocationConfiguration(MyLocationConfiguration.LocationMode.NORMAL, true, null)
        );

        // 注册地图长按监听器，用于手动选择 PDR 起点
        mBaiduMap.setOnMapLongClickListener(this::showManualStartPointDialog);

        // 初始化定位客户端、PDR 广播接收器，并在需要时申请定位权限
        initLocationClient();
        initPdrReceiver();
        requestLocationPermissionIfNeeded();

        // 绑定按钮点击事件
        btnLocate.setOnClickListener(v -> showHeightDialog());
        btnStart.setOnClickListener(v -> startPdr());
        btnStop.setOnClickListener(v -> stopPdr());
        btnReset.setOnClickListener(v -> resetPdr());

        // 跳转到传感器数据监控界面
        Button btnData = findViewById(R.id.btnData);
        btnData.setOnClickListener(v -> {
            Intent intent = new Intent(MainActivity.this, DataActivity.class);
            startActivity(intent);
        });

        // 初始化状态面板显示
        renderIdleStatus();
    }

    /**
     * 页面恢复时注册 BroadcastReceiver，并恢复地图渲染。
     * <p>
     * Receiver 在 onPause 中注销，因此每次 onResume 都需要重新注册，
     * 通过 {@code receiverRegistered} 标志防止重复注册。
     * </p>
     */
    @Override
    protected void onResume() {
        super.onResume();
        mMapView.onResume();
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter(SensorService.ACTION_SENSOR);
            // Android 13（TIRAMISU）起必须显式声明 Receiver 的导出属性
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(pdrReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(pdrReceiver, filter);
            }
            receiverRegistered = true;
        }
    }

    /**
     * 页面暂停时注销 BroadcastReceiver，并暂停地图渲染，节省资源。
     */
    @Override
    protected void onPause() {
        super.onPause();
        if (receiverRegistered) {
            unregisterReceiver(pdrReceiver);
            receiverRegistered = false;
        }
        mMapView.onPause();
    }

    /**
     * Activity 销毁时释放所有资源：
     * 注销 Receiver、停止定位、禁用我的位置图层、销毁地图。
     */
    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (receiverRegistered) {
            unregisterReceiver(pdrReceiver);
            receiverRegistered = false;
        }
        if (mLocationClient != null && mLocationClient.isStarted()) {
            mLocationClient.stop();
        }
        if (mBaiduMap != null) {
            mBaiduMap.setMyLocationEnabled(false);
        }
        mMapView.onDestroy();
    }

    // ====================================================
    //  初始化
    // ====================================================

    /**
     * 初始化百度定位客户端，配置为高精度模式（GPS + 网络融合）。
     * <p>
     * {@code setScanSpan(0)} 表示仅定位一次，结合 {@link MyLocationListener}
     * 中的 {@code mLocationClient.stop()} 实现单次定位以节省电量。
     * </p>
     */
    private void initLocationClient() {
        try {
            mLocationClient = new LocationClient(getApplicationContext());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        LocationClientOption option = new LocationClientOption();
        option.setLocationMode(LocationClientOption.LocationMode.Hight_Accuracy); // 高精度模式
        option.setOpenGps(true);         // 开启 GPS
        option.setCoorType("bd09ll");    // 坐标系与地图保持一致
        option.setIsNeedAddress(true);   // 返回详细地址信息
        option.setScanSpan(0);           // 单次定位（不循环）
        mLocationClient.setLocOption(option);
        mLocationClient.registerLocationListener(new MyLocationListener());
    }

    /**
     * 初始化 PDR 广播接收器。
     * <p>
     * 接收来自 {@link SensorService} 的 {@code ACTION_SENSOR} 广播，
     * 根据 Intent 中的 {@code hasPdrUpdate} 字段决定是否更新界面与轨迹：
     * <ul>
     *   <li>type == -1：服务状态通知（传感器可用性变化），仅刷新状态面板</li>
     *   <li>hasPdrUpdate == false：无步态更新，跳过处理</li>
     *   <li>hasPdrUpdate == true：包含步数、航向角、经纬度等 PDR 数据，更新界面与轨迹</li>
     * </ul>
     * </p>
     */
    private void initPdrReceiver() {
        pdrReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // 同步 PDR 运行状态
                isPdrRunning = intent.getBooleanExtra("isPdrRunning", isPdrRunning);

                // type == -1 表示这是服务状态广播（非传感器数据），仅刷新面板后返回
                if (intent.getIntExtra("type", 0) == -1) {
                    renderIdleStatus();
                    return;
                }

                // 没有 PDR 步态更新时跳过（仅传感器原始数据广播）
                if (!intent.getBooleanExtra("hasPdrUpdate", false)) {
                    return;
                }

                // 提取步数与航向角并缓存，供页面刷新时复用
                latestStepCount  = intent.getIntExtra("stepCount", latestStepCount);
                latestHeadingDeg = intent.getFloatExtra("headingDeg", latestHeadingDeg);

                // 提取经纬度（服务端在有原点时才会写入，否则为 NaN）
                double currentLat = intent.getDoubleExtra("currentLat", Double.NaN);
                double currentLon = intent.getDoubleExtra("currentLon", Double.NaN);

                // 更新状态面板文字
                updatePdrStatus(latestStepCount, latestHeadingDeg);

                // 若坐标有效，更新地图上的位置标记并追加轨迹点
                if (!Double.isNaN(currentLat) && !Double.isNaN(currentLon)) {
                    updateCurrentLocationMarker(currentLat, currentLon, latestHeadingDeg);
                    appendTrackPoint(new LatLng(currentLat, currentLon));
                }
            }
        };
    }

    // ====================================================
    //  权限
    // ====================================================

    /**
     * 若尚未获取定位权限，则向用户发起权限申请。
     * 结果通过 {@link #onRequestPermissionsResult} 回调返回。
     */
    private void requestLocationPermissionIfNeeded() {
        if (hasLocationPermission()) {
            return;
        }
        ActivityCompat.requestPermissions(
                this,
                new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                },
                REQUEST_LOCATION_PERMISSION
        );
    }

    /**
     * 检查精确定位与粗略定位权限是否均已授予。
     *
     * @return 两项权限均已授予时返回 {@code true}
     */
    private boolean hasLocationPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 处理权限申请结果，给出相应的 Toast 提示。
     */
    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_LOCATION_PERMISSION) {
            return;
        }
        if (hasLocationPermission()) {
            Toast.makeText(this, "定位权限已获取", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "定位权限被拒绝", Toast.LENGTH_SHORT).show();
        }
    }

    // ====================================================
    //  起点设置
    // ====================================================

    /**
     * 弹出身高输入对话框。
     * <p>
     * 用户输入身高（cm 或 m 均可识别）后点击"定位"，
     * 系统解析身高并触发 GPS 定位流程。
     * </p>
     */
    private void showHeightDialog() {
        EditText editText = new EditText(this);
        editText.setHint("Enter height in cm, e.g. 170");
        // 预填充当前身高（cm），方便用户修改
        editText.setText(String.format(Locale.US, "%.0f", userHeightMeters * 100f));

        new AlertDialog.Builder(this)
                .setTitle("设置身高")
                .setMessage("身高将用于步长估计。")
                .setView(editText)
                .setPositiveButton("定位", (dialog, which) -> {
                    userHeightMeters = parseHeightMeters(editText.getText().toString().trim());
                    startLocationRequest(); // 解析完身高后立即启动定位
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 解析用户输入的身高字符串，自动识别 cm 与 m 两种输入格式。
     * <p>
     * 合法范围：1.2 m ～ 2.2 m。超出范围或格式错误时返回默认值 {@link #DEFAULT_HEIGHT_METERS}。
     * </p>
     *
     * @param input 用户输入的字符串（如 "170" 或 "1.70"）
     * @return 解析后的身高（米）
     */
    private float parseHeightMeters(String input) {
        if (input.isEmpty()) {
            return DEFAULT_HEIGHT_METERS;
        }
        try {
            float rawValue = Float.parseFloat(input);
            // 输入值大于 3 时判断为 cm 单位，自动转换为 m
            if (rawValue > 3f) {
                rawValue /= 100f;
            }
            if (rawValue < 1.2f || rawValue > 2.2f) {
                Toast.makeText(this, "Invalid height, use 1.70 m", Toast.LENGTH_SHORT).show();
                return DEFAULT_HEIGHT_METERS;
            }
            return rawValue;
        } catch (NumberFormatException e) {
            Toast.makeText(this, "Invalid height, use 1.70 m", Toast.LENGTH_SHORT).show();
            return DEFAULT_HEIGHT_METERS;
        }
    }

    /**
     * 启动百度 GPS 定位请求（自动定位模式）。
     * <p>
     * 定位结果由 {@link MyLocationListener#onReceiveLocation} 处理，
     * 成功后自动调用 {@link #startOrResetPdrService} 完成起点初始化。
     * </p>
     */
    private void startLocationRequest() {
        if (!hasLocationPermission()) {
            Toast.makeText(this, "需要定位权限", Toast.LENGTH_SHORT).show();
            requestLocationPermissionIfNeeded();
            return;
        }
        startMode = "自动定位";
        // 定位期间先显示"定位中"状态
        textPdrStatus.setText(String.format(Locale.US,
                "PDR\n状态：定位中\n模式：%s\n身高：%.2f m\n步数：%d\n航向角：%.1f°",
                startMode, userHeightMeters, latestStepCount, latestHeadingDeg));
        Toast.makeText(this, "开始定位...", Toast.LENGTH_SHORT).show();
        // 若上次定位未结束，先停止再重新启动
        if (mLocationClient.isStarted()) {
            mLocationClient.stop();
        }
        mLocationClient.start();
    }

    /**
     * 响应地图长按事件，弹出对话框确认是否以该点作为 PDR 起点（手动定位模式）。
     *
     * @param point 用户长按位置的地理坐标（BD09LL 坐标系）
     */
    private void showManualStartPointDialog(LatLng point) {
        new AlertDialog.Builder(this)
                .setTitle("使用该点作为起点？")
                .setMessage(String.format(Locale.US,
                        "将该点设置为 PDR 起点？\n纬度：%.6f\n经度：%.6f",
                        point.latitude, point.longitude))
                .setPositiveButton("使用该点", (dialog, which) -> {
                    // 若正在 GPS 定位则先停止，避免自动定位覆盖手动选点结果
                    if (mLocationClient.isStarted()) {
                        mLocationClient.stop();
                    }
                    startMode = "手动定位";
                    currentStartPoint = point;
                    // 地图缩放到 19 级并居中到手动选点位置
                    mBaiduMap.animateMapStatus(MapStatusUpdateFactory.newLatLngZoom(point, 19));
                    updateCurrentLocationMarker(point.latitude, point.longitude, 0f);
                    Toast.makeText(this, "已设置手动起点", Toast.LENGTH_SHORT).show();
                    startOrResetPdrService(point.latitude, point.longitude);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 向 {@link SensorService} 发送 {@code ACTION_RESET_PDR} 指令，
     * 重置所有 PDR 状态并以指定坐标作为新的起点。
     * <p>
     * 同时清除界面上的历史轨迹，将步数与航向角归零。
     * </p>
     *
     * @param lat 起点纬度（BD09LL）
     * @param lon 起点经度（BD09LL）
     */
    private void startOrResetPdrService(double lat, double lon) {
        currentStartPoint = new LatLng(lat, lon);
        latestStepCount  = 0;
        latestHeadingDeg = 0f;
        clearPdrTrack(currentStartPoint); // 清除地图上的旧轨迹

        Intent intent = new Intent(this, SensorService.class);
        intent.setAction(SensorService.ACTION_RESET_PDR);
        intent.putExtra("lat", lat);
        intent.putExtra("lon", lon);
        intent.putExtra("heightMeters", userHeightMeters);
        startService(intent);

        isPdrRunning = true;
        renderIdleStatus();
    }

    // ====================================================
    //  PDR 控制
    // ====================================================

    /**
     * 开始 PDR 推算。
     * <p>
     * 向 SensorService 发送 {@code ACTION_START_PDR}，
     * 服务收到后将 {@code isPdrRunning} 置为 true，开始在步态检测时累积位置。
     * 调用前必须已通过定位或手动选点设置起点，否则弹出提示并中止。
     * </p>
     */
    private void startPdr() {
        if (currentStartPoint == null) {
            Toast.makeText(this, "请先设置起点", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(this, SensorService.class);
        intent.setAction(SensorService.ACTION_START_PDR);
        startService(intent);
        isPdrRunning = true;
        renderIdleStatus();
    }

    /**
     * 停止 PDR 推算。
     * <p>
     * 向 SensorService 发送 {@code ACTION_STOP_PDR}，
     * 服务收到后将 {@code isPdrRunning} 置为 false，步态检测继续但不再更新位置。
     * 传感器采集不中断，轨迹保留在地图上。
     * </p>
     */
    private void stopPdr() {
        Intent intent = new Intent(this, SensorService.class);
        intent.setAction(SensorService.ACTION_STOP_PDR);
        startService(intent);
        isPdrRunning = false;
        renderIdleStatus();
    }

    /**
     * 重置 PDR 推算。
     * <p>
     * 以 {@link #currentStartPoint} 为起点重新调用 {@link #startOrResetPdrService}，
     * 清除历史轨迹并将服务端所有 PDR 状态归零。
     * 若尚未设置起点则弹出提示并中止。
     * </p>
     */
    private void resetPdr() {
        if (currentStartPoint == null) {
            Toast.makeText(this, "当前没有可重置的起点", Toast.LENGTH_SHORT).show();
            return;
        }
        startOrResetPdrService(currentStartPoint.latitude, currentStartPoint.longitude);
        Toast.makeText(this, "PDR 已重置", Toast.LENGTH_SHORT).show();
    }

    // ====================================================
    //  地图与轨迹
    // ====================================================

    /**
     * 清除地图上的历史 PDR 轨迹覆盖物，并以起点初始化轨迹点列表。
     *
     * @param startPoint 新的起点坐标，作为轨迹列表的第一个点
     */
    private void clearPdrTrack(LatLng startPoint) {
        pdrTrackPoints.clear();
        pdrTrackPoints.add(startPoint); // 起点作为轨迹的第一个节点
        if (pdrTrackOverlay != null) {
            pdrTrackOverlay.remove();   // 移除旧的 Polyline 覆盖物
            pdrTrackOverlay = null;
        }
        updateCurrentLocationMarker(startPoint.latitude, startPoint.longitude, 0f);
    }

    /**
     * 将新坐标点追加到轨迹列表并重新绘制 Polyline。
     * <p>
     * 追加前检查新点与末点的经纬度差，若两点重合（差值 &lt; 1e-9°）则跳过，
     * 避免相同位置点导致 Polyline 无效线段。
     * </p>
     *
     * @param point 待追加的地理坐标点
     */
    private void appendTrackPoint(LatLng point) {
        if (!pdrTrackPoints.isEmpty()) {
            LatLng lastPoint = pdrTrackPoints.get(pdrTrackPoints.size() - 1);
            if (Math.abs(lastPoint.latitude  - point.latitude)  < 1e-9
                    && Math.abs(lastPoint.longitude - point.longitude) < 1e-9) {
                return; // 与上一个点重合，跳过
            }
        }
        pdrTrackPoints.add(point);
        drawPdrTrack();
    }

    /**
     * 在地图上绘制 PDR 推算轨迹 Polyline。
     * <p>
     * 每次调用都会移除旧覆盖物后重新添加完整的 Polyline，
     * 同时将地图视角平移至最新位置点。
     * 轨迹点数少于 2 时不绘制（无法构成线段）。
     * </p>
     */
    private void drawPdrTrack() {
        if (pdrTrackPoints.size() < 2) {
            return;
        }
        if (pdrTrackOverlay != null) {
            pdrTrackOverlay.remove(); // 先移除旧覆盖物，避免叠加
        }
        // 绘制橙色半透明轨迹线（#AAFF6B00），线宽 8 dp
        pdrTrackOverlay = mBaiduMap.addOverlay(
                new PolylineOptions()
                        .width(8)
                        .color(0xAAFF6B00)
                        .points(pdrTrackPoints)
        );
        // 地图视角跟随最新位置点平移
        LatLng latestPoint = pdrTrackPoints.get(pdrTrackPoints.size() - 1);
        mBaiduMap.animateMapStatus(MapStatusUpdateFactory.newLatLng(latestPoint));
    }

    /**
     * 更新地图上"我的位置"蓝点的坐标与朝向。
     * <p>
     * 将 PDR 推算的当前经纬度与航向角传入百度地图 SDK，
     * 使蓝点实时反映行人的位置和行进方向。
     * </p>
     *
     * @param lat          当前纬度（BD09LL）
     * @param lon          当前经度（BD09LL）
     * @param directionDeg 行进方向角（度，正北为 0°，顺时针为正）
     */
    private void updateCurrentLocationMarker(double lat, double lon, float directionDeg) {
        MyLocationData locData = new MyLocationData.Builder()
                .accuracy(1.0f)          // 精度圈半径（米），PDR 场景下设为 1 m 仅作展示
                .direction(directionDeg) // 箭头方向与航向角同步
                .latitude(lat)
                .longitude(lon)
                .build();
        mBaiduMap.setMyLocationData(locData);
    }

    // ====================================================
    //  状态面板
    // ====================================================

    /**
     * 收到 PDR 步态更新广播后刷新状态面板，显示最新步数和航向角。
     *
     * @param stepCount  当前累计步数
     * @param headingDeg 当前航向角（度）
     */
    private void updatePdrStatus(int stepCount, float headingDeg) {
        textPdrStatus.setText(String.format(Locale.US,
                "PDR\n状态：%s\n模式：%s\n身高：%.2f m\n步数：%d\n航向角：%.1f°",
                isPdrRunning ? "运行中" : "已停止",
                startMode,
                userHeightMeters,
                stepCount,
                headingDeg));
    }

    /**
     * 在无 PDR 更新数据（如服务状态变化、页面恢复）时刷新状态面板，
     * 复用 {@link #latestStepCount} 和 {@link #latestHeadingDeg} 缓存值。
     */
    private void renderIdleStatus() {
        textPdrStatus.setText(String.format(Locale.US,
                "PDR\n状态：%s\n模式：%s\n身高：%.2f m\n步数：%d\n航向角：%.1f°",
                isPdrRunning ? "运行中" : "已停止",
                startMode,
                userHeightMeters,
                latestStepCount,
                latestHeadingDeg));
    }

    // ====================================================
    //  内部类：GPS 定位回调
    // ====================================================

    /**
     * 百度定位结果回调，继承自 {@link BDAbstractLocationListener}。
     * <p>
     * 仅处理首次有效定位结果（{@code locType != 62}），
     * 定位成功后立即停止定位以节省电量，并将结果作为 PDR 起点传入服务。
     * </p>
     */
    public class MyLocationListener extends BDAbstractLocationListener {

        /**
         * 收到定位结果时的回调。
         *
         * @param location 百度定位结果对象，包含经纬度、精度、坐标类型等信息
         */
        @Override
        public void onReceiveLocation(BDLocation location) {
            // locType == 62 表示定位失败（网络不可用等），直接忽略
            if (location == null || location.getLocType() == 62) {
                return;
            }

            double lat = location.getLatitude();
            double lon = location.getLongitude();
            LatLng point = new LatLng(lat, lon);

            // 将定位蓝点更新到 GPS 实际坐标，精度圈使用真实 radius
            MyLocationData locData = new MyLocationData.Builder()
                    .accuracy(location.getRadius())
                    .direction(0f)
                    .latitude(lat)
                    .longitude(lon)
                    .build();
            mBaiduMap.setMyLocationData(locData);

            // 首次定位成功时自动将地图缩放至 18 级并居中到当前位置
            if (firstFix) {
                mBaiduMap.animateMapStatus(
                        MapStatusUpdateFactory.newLatLngZoom(point, 18)
                );
                firstFix = false;
            }

            // 单次定位完成后立即停止，避免持续耗电
            mLocationClient.stop();
            Toast.makeText(MainActivity.this, "初始位置已确认", Toast.LENGTH_SHORT).show();

            // 更新蓝点并将该坐标作为 PDR 起点初始化服务
            updateCurrentLocationMarker(lat, lon, 0f);
            startOrResetPdrService(lat, lon);
        }
    }
}