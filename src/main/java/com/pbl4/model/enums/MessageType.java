package com.pbl4.model.enums;

/**
 * Dinh nghia loai thong diep trao doi qua mang Socket TCP giua Master va Workers.
 */
public enum MessageType {
    /** Worker gui den Master de dang ky tham gia cum */
    PING, PONG, REGISTER_REJECTED, REGISTER_REQUIRED, TASK_ACCEPTED, TASK_REJECTED, RESULT_ACK, RESULT_RETRY,
    REGISTER_WORKER,
    
    /** Master xac nhan dang ky thanh cong */
    REGISTER_ACK,
    
    /** Master gui tac vu can thuc thi cho Worker */
    ASSIGN_TASK,
    
    /** Worker tra ve ket qua tinh toan cua tac vu cho Master */
    TASK_RESULT,
    
    /** Worker gui dinh ky de bao hieu con song */
    HEARTBEAT,
    
    /** Master phan hoi heartbeat */
    HEARTBEAT_ACK,
    
    /** Master bat/tat trang thai hoat dong cua Worker (On/Off) */
    SET_WORKER_STATE,
    
    /** Lenh dung Worker */
    SHUTDOWN, CANCEL_TASK, CANCEL_ACK, TASK_PROGRESS, RESTART_PROCESS_GROUP, RESTART_ACK,

    /** Chuyen huong Worker sang Master moi trong luc dang chay */
    RETARGET_MASTER, RETARGET_ACK
}
