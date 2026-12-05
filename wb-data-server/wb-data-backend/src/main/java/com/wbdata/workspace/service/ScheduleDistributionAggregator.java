package com.wbdata.workspace.service;

import com.wbdata.schedule.HourlyCronHours;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.ScheduleDistribution;
import com.wbdata.workspace.dto.WorkspaceDashboardResponse.SchedulePeriodBreakdown;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 聚合离线任务的调度周期分布与 24 小时 Cron 触发高峰分布。
 */
public final class ScheduleDistributionAggregator {

    private ScheduleDistributionAggregator() {
    }

    public record FlowScheduleInput(
            boolean parseOk,
            boolean hasSchedule,
            boolean enabled,
            String period,
            String cron
    ) {
    }

    public record WeightedFlowScheduleInput(
            boolean parseOk,
            boolean hasSchedule,
            boolean enabled,
            String period,
            String cron,
            int weight
    ) {
    }

    public static ScheduleDistribution aggregate(List<FlowScheduleInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return empty();
        }
        List<WeightedFlowScheduleInput> weighted = new ArrayList<>(inputs.size());
        for (FlowScheduleInput input : inputs) {
            if (input != null) {
                weighted.add(new WeightedFlowScheduleInput(
                        input.parseOk(), input.hasSchedule(), input.enabled(), input.period(), input.cron(), 1));
            }
        }
        return aggregateWeighted(weighted);
    }

    public static ScheduleDistribution aggregateWeighted(List<WeightedFlowScheduleInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return empty();
        }
        int totalFlowCount = 0;
        int scheduledFlowCount = 0;
        int daily = 0;
        int hourly = 0;
        int weekly = 0;
        int other = 0;
        int manual = 0;
        int[] hourlyCounts = new int[24];

        for (WeightedFlowScheduleInput input : inputs) {
            if (input == null || input.weight() <= 0) {
                continue;
            }
            int w = input.weight();
            totalFlowCount += w;
            if (!input.parseOk() || !input.hasSchedule() || !input.enabled()) {
                manual += w;
                continue;
            }
            scheduledFlowCount += w;
            String period = input.period() == null ? "" : input.period().trim().toUpperCase(Locale.ROOT);
            switch (period) {
                case "DAILY" -> daily += w;
                case "HOURLY" -> hourly += w;
                case "WEEKLY" -> weekly += w;
                default -> other += w;
            }
            addCronHours(input.cron(), hourlyCounts, w);
        }

        int peakCount = 0;
        Integer peakHour = null;
        List<Integer> hourList = new ArrayList<>(24);
        for (int hour = 0; hour < 24; hour++) {
            int count = hourlyCounts[hour];
            hourList.add(count);
            if (count > peakCount) {
                peakCount = count;
                peakHour = hour;
            }
        }

        return new ScheduleDistribution(
                totalFlowCount,
                scheduledFlowCount,
                peakHour,
                peakCount,
                List.copyOf(hourList),
                new SchedulePeriodBreakdown(daily, hourly, weekly, other, manual)
        );
    }

    public static ScheduleDistribution empty() {
        List<Integer> zeros = new ArrayList<>(24);
        for (int i = 0; i < 24; i++) {
            zeros.add(0);
        }
        return new ScheduleDistribution(
                0,
                0,
                null,
                0,
                List.copyOf(zeros),
                new SchedulePeriodBreakdown(0, 0, 0, 0, 0)
        );
    }

    private static void addCronHours(String cron, int[] hourlyCounts, int weight) {
        if (cron == null || cron.isBlank()) {
            return;
        }
        String[] parts = cron.trim().split("\\s+");
        if (parts.length != 5) {
            return;
        }
        String hourField = parts[1].trim();
        Integer singleHour = parseHourInt(hourField);
        if (singleHour != null) {
            hourlyCounts[singleHour] += weight;
            return;
        }
        Optional<Set<Integer>> hours = HourlyCronHours.parseHourField(hourField);
        if (hours.isPresent()) {
            for (Integer hour : hours.get()) {
                if (hour != null && hour >= 0 && hour <= 23) {
                    hourlyCounts[hour] += weight;
                }
            }
        }
    }

    private static Integer parseHourInt(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        for (int i = 0; i < token.length(); i++) {
            if (!Character.isDigit(token.charAt(i))) {
                return null;
            }
        }
        try {
            int value = Integer.parseInt(token);
            return value >= 0 && value <= 23 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
