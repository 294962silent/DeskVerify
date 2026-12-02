package com.echomind.saas.chat;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatPolicyProperties.class)
public class ChatPolicyConfiguration {
}
