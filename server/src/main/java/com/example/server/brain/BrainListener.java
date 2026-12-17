package com.example.server.brain;

import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "videobrain.mq.enabled", havingValue = "true", matchIfMissing = true)
@RocketMQMessageListener(
    topic = "${videobrain.mq.topic:videobrain-index}",
    consumerGroup = "${videobrain.mq.group:videobrain-indexer}",
    consumeThreadNumber = 2,
    consumeThreadMax = 2,
    maxReconsumeTimes = 1)
public class BrainListener implements RocketMQListener<String> {
  private final BrainJobs jobs;

  public BrainListener(BrainJobs jobs) {
    this.jobs = jobs;
  }

  @Override
  public void onMessage(String value) {
    if (value != null && value.matches("[1-9][0-9]{0,17}")) jobs.consume(Long.parseLong(value));
  }
}
