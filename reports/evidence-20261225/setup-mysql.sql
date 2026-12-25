CREATE DATABASE IF NOT EXISTS fa_qa_20261225_1315 CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE fa_qa_20261225_1315;
DROP TABLE IF EXISTS fa_attendance_event;
DROP TABLE IF EXISTS fa_face_template;
DROP TABLE IF EXISTS fa_employee;
CREATE TABLE fa_employee (
 employee_id VARCHAR(64) COLLATE utf8mb4_bin PRIMARY KEY,
 employee_name VARCHAR(100) NOT NULL,
 active BOOLEAN NOT NULL DEFAULT TRUE,
 updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;
CREATE TABLE fa_face_template (
 template_id VARCHAR(36) PRIMARY KEY,
 employee_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
 model_version VARCHAR(64) NOT NULL,
 feature BLOB NOT NULL,
 created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 INDEX idx_face_employee(employee_id),
 CONSTRAINT fk_face_employee FOREIGN KEY(employee_id) REFERENCES fa_employee(employee_id)
) ENGINE=InnoDB;
CREATE TABLE fa_attendance_event (
 event_id VARCHAR(36) PRIMARY KEY,
 employee_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
 employee_name VARCHAR(100) NOT NULL,
 device_id VARCHAR(64) NOT NULL,
 occurred_at VARCHAR(40) NOT NULL,
 punch_type VARCHAR(20) NOT NULL,
 similarity DOUBLE NOT NULL,
 received_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 INDEX idx_event_employee(employee_id,occurred_at)
) ENGINE=InnoDB;
INSERT INTO fa_employee(employee_id,employee_name,active) VALUES
 ('E10001','张三',1),('E10002','李四',1),('E10003','王五',1),('E10004','赵六',1),
 ('E10005','钱七',1),('E10006','孙八',1),('E10007','周九',1),('E10008','吴十',1),
 ('E10009','郑一',1),('E10010','冯二',1),('E10011','陈三',1),('E10012','褚四',1),
 ('E19901','停用甲',0),('E19902','停用乙',0);
