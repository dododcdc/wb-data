package com.wbdata.environment.service;

public interface EnvironmentUsagePort {

    long countActiveReferences(String envCode);
}
