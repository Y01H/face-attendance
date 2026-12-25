package cn.weishi.attendance.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 第三方考勤反馈协议 1.0。两种模式均使用首次确认的身份和时间。 */
public final class AttendanceFeedback {
    /** 协议版本号，与第三方约定不变。 */
    public final String schemaVersion = "1.0";
    /** 打卡事件的唯一标识，用于第三方幂等去重。 */
    public final String eventId;
    /** 员工工号/唯一编号。 */
    public final String employeeId;
    /** 识别确认时的员工姓名。 */
    public final String employeeName;
    /** 产生该打卡事件的终端设备 ID。 */
    public final String deviceId;
    /** 工位唯一编号，首次发送时绑定，重试时复用。 */
    @JsonProperty("stationUuId")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public final String stationUuid;
    /** 打卡发生的 ISO 8601 时间戳（含时区偏移）。 */
    public final String occurredAt;
    /** 打卡类型，如 ON / OFF / OUT / BACK 等。 */
    public final String punchType;
    /** SUCCESS 表示终端已确认身份。本地保存、班次判定与第三方接收状态另行处理。 */
    public final String attendanceResult = "SUCCESS";
    /** 当前考勤事件由人脸识别产生。 */
    public final String recognitionMethod = "FACE";
    /** SFace 余弦相似度，不是识别正确概率。 */
    public final double similarity;

    /**
     * 由内存中的识别结果或本地打卡记录构造反馈体。
     * 所有字段取自 event，重试发送时内容保持不变。
     *
     * @param event 已经连续帧确认的事件
     */
    public AttendanceFeedback(Records.Event event) {
        eventId = event.eventId;
        employeeId = event.employeeId;
        employeeName = event.employeeName;
        deviceId = event.deviceId;
        stationUuid = event.stationUuid;
        occurredAt = event.occurredAt;
        punchType = event.punchType;
        similarity = event.similarity;
    }
}
