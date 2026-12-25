package cn.weishi.attendance.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 考勤系统数据记录模型，包含员工、人脸模板、快照和打卡事件等核心数据结构。
 * 外层类用于归集相关模型，无需实例化。
 */
public final class Records {

    /** 私有构造方法，防止实例化 */
    private Records() {
    }

    /**
     * 员工信息
     */
    public static class Employee {
        /** 员工唯一标识 */
        public String employeeId;
        /** 员工姓名 */
        public String name;
        /** 员工是否处于活跃状态 */
        public boolean active;

        /** 无参构造方法，用于 Jackson 反序列化 */
        public Employee() {
        }

        /**
         * 全参构造方法
         *
         * @param id     员工唯一标识
         * @param name   员工姓名
         * @param active 员工是否处于活跃状态
         */
        public Employee(String id, String name, boolean active) {
            this.employeeId = id;
            this.name = name;
            this.active = active;
        }
    }

    /**
     * 人脸特征模板，用于存储员工的人脸识别数据。
     */
    public static class Template {
        /** 模板唯一标识 */
        public String templateId;
        /** 关联的员工 ID */
        public String employeeId;
        /** 人脸模型版本号，用于兼容性管理 */
        public String modelVersion;
        /** 加密后的人脸特征数据（不参与 JSON 序列化） */
        @JsonIgnore
        public byte[] encryptedFeature;
        /** 人脸特征向量（不参与 JSON 序列化） */
        @JsonIgnore
        public float[] vector;
    }

    /**
     * 数据快照，记录某一时刻从云端拉取的完整员工及模板数据。
     */
    public static class Snapshot {
        /** 快照包含的员工列表 */
        public List<Employee> employees = new ArrayList<>();
        /** 快照包含的人脸模板列表 */
        public List<Template> templates = new ArrayList<>();
        /** 快照拉取时间戳（毫秒） */
        public long fetchedAt;
    }

    /**
     * 已确认的识别结果。打卡模式将其持久化，仅识别模式只在内存中等待发送。
     */
    public static class Event {
        /** 事件唯一标识 */
        public String eventId;
        /** 打卡员工 ID */
        public String employeeId;
        /** 打卡员工姓名 */
        public String employeeName;
        /** 产生该事件的设备 ID */
        public String deviceId;
        /** 首次上报时绑定的工位 ID。只由上报协议单独序列化，事件查询保持原格式。 */
        @JsonIgnore
        public String stationUuid;
        /** 打卡发生的时间（ISO 8601 格式） */
        public String occurredAt;
        /** 打卡类型（如：上班、下班） */
        public String punchType;
        /** 人脸识别相似度分值 */
        public double similarity;
        /** 云端同步状态 */
        public String cloudStatus;
        /** 远端服务器同步状态 */
        public String remoteStatus;
        /** 已重试次数 */
        public int retryCount;
        /** 最后一次失败的错误信息 */
        public String lastError;
        /** 下次重试的时间戳（毫秒） */
        public long nextAttempt;

        /** 首次确认时固定事件 ID 和时间，重试时复用，不保留人脸图像或特征。 */
        public static Event recognized(String employeeId, String name, double similarity,
                                       String deviceId, String punchType, long now) {
            Event event = new Event();
            event.eventId = UUID.randomUUID().toString();
            event.employeeId = employeeId;
            event.employeeName = name;
            event.similarity = similarity;
            event.deviceId = deviceId;
            event.punchType = punchType;
            event.occurredAt = Instant.ofEpochMilli(now).toString();
            return event;
        }

        /** 第一次失败后等待 5 秒，以后逐次翻倍，最长 1 小时。 */
        public static long retryAt(int retry, long now) {
            return now + Math.min(3600L, 5L * (1L << Math.min(10, retry - 1))) * 1000L;
        }
    }
}
