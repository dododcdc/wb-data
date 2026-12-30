package com.wbdata.offline.config;

public enum TransferDeployMode {
    LOCAL("local"),
    CLUSTER("cluster");

    private final String cliFlagValue;

    TransferDeployMode(String cliFlagValue) {
        this.cliFlagValue = cliFlagValue;
    }

    public String cliFlagValue() {
        return cliFlagValue;
    }
}
