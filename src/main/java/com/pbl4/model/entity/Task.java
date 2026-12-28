package com.pbl4.model.entity;

import com.pbl4.model.enums.TaskType;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.HashMap;
import java.util.Map;

/**
 * Đại diện cho một đơn vị công việc (Task) được Master chia nhỏ và gửi tới Worker.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Task {
    public String attemptId;
    public String masterSession;
    public String workerSession;
    public long workUnits = 1;
    /** Problem dimension used locally by Master to bucket EWMA profiles (not sent on wire). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public int problemDim = 0;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.util.function.Supplier<Map<String, Object>> payloadFactory;
    public void deferPayload(java.util.function.Supplier<Map<String, Object>> factory) { payloadFactory = factory; }
    public void materializePayload() { if (payloadFactory != null) payload = payloadFactory.get(); }
    public void clearMaterializedPayload() { if (payloadFactory != null) payload = new HashMap<>(); }
    public void releasePayload() { payloadFactory = null; payload.clear(); }
    private String taskId;
    private String jobId;
    private TaskType taskType;
    private Map<String, Object> payload = new HashMap<>();
    private String workerAssigned;
    private long createdAt;
    private int retryCount = 0;

    public Task() {
        this.createdAt = System.currentTimeMillis();
    }

    public Task(String taskId, String jobId, TaskType taskType) {
        this.taskId = taskId;
        this.jobId = jobId;
        this.taskType = taskType;
        this.createdAt = System.currentTimeMillis();
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getJobId() {
        return jobId;
    }

    public void setJobId(String jobId) {
        this.jobId = jobId;
    }

    public TaskType getTaskType() {
        return taskType;
    }

    public void setTaskType(TaskType taskType) {
        this.taskType = taskType;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }

    public Task addPayload(String key, Object value) {
        if (this.payload == null) {
            this.payload = new HashMap<>();
        }
        this.payload.put(key, value);
        return this;
    }

    public Object getPayloadValue(String key) {
        return payload != null ? payload.get(key) : null;
    }

    public boolean hasPayload(String key) {
        return payload != null && payload.containsKey(key) && payload.get(key) != null;
    }

    public Object getPayloadOrDefault(String key, Object defaultValue) {
        Object val = getPayloadValue(key);
        return val != null ? val : defaultValue;
    }

    public String getWorkerAssigned() {
        return workerAssigned;
    }

    public void setWorkerAssigned(String workerAssigned) {
        this.workerAssigned = workerAssigned;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public void undoRetry() { retryCount = Math.max(0, retryCount - 1); }
    public void incrementRetryCount() {
        this.retryCount++;
    }

    @Override
    public String toString() {
        return "Task{" +
                "taskId='" + taskId + '\'' +
                ", jobId='" + jobId + '\'' +
                ", type=" + taskType +
                ", worker='" + workerAssigned + '\'' +
                '}';
    }
}
