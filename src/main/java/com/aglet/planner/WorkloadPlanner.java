package com.aglet.planner;

import java.sql.SQLException;

public interface WorkloadPlanner {
    String workloadType();

    void handle(String payload) throws SQLException;
}
