package com.squaretoast.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on {@code @Scheduled} jobs (K8: the kitchen's prep-time release). */
@Configuration
@EnableScheduling
class SchedulingConfig {}
