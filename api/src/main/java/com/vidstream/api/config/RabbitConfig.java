package com.vidstream.api.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.retry.RepublishMessageRecoverer;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitConfig {

    // Queue and exchange names as constants — referenced from TranscodeWorker
    public static final String EXCHANGE        = "videos";
    public static final String TRANSCODE_QUEUE = "video.transcode";
    public static final String TRANSCODE_KEY   = "transcode";

    public static final String DLQ_EXCHANGE    = "videos.dlq";
    public static final String DLQ_QUEUE       = "video.transcode.dlq";
    public static final String DLQ_KEY         = "dlq";

    // --- Exchanges ---

    @Bean
    public DirectExchange videosExchange() {
        return new DirectExchange(EXCHANGE, true, false);
        // true = durable (survives RabbitMQ restart), false = don't auto-delete
    }

    @Bean
    public DirectExchange dlqExchange() {
        return new DirectExchange(DLQ_EXCHANGE, true, false);
    }

    // --- Queues ---

    @Bean
    public Queue transcodeQueue() {
        // x-dead-letter-exchange: when a message is nacked (rejected), RabbitMQ
        // automatically routes it to the DLQ exchange instead of dropping it.
        return QueueBuilder.durable(TRANSCODE_QUEUE)
                .withArgument("x-dead-letter-exchange", DLQ_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", DLQ_KEY)
                .build();
    }

    @Bean
    public Queue dlqQueue() {
        return QueueBuilder.durable(DLQ_QUEUE).build();
    }

    // --- Bindings (exchange → queue via routing key) ---

    @Bean
    public Binding transcodeBinding(Queue transcodeQueue, DirectExchange videosExchange) {
        return BindingBuilder.bind(transcodeQueue).to(videosExchange).with(TRANSCODE_KEY);
    }

    @Bean
    public Binding dlqBinding(Queue dlqQueue, DirectExchange dlqExchange) {
        return BindingBuilder.bind(dlqQueue).to(dlqExchange).with(DLQ_KEY);
    }

    // --- Message serialization ---
    // Default Spring AMQP serialization is Java binary format — fragile and unreadable.
    // Jackson2JsonMessageConverter serializes message objects to JSON instead.

    @Bean
    public MessageConverter messageConverter(ObjectMapper objectMapper) {
        return new Jackson2JsonMessageConverter(objectMapper);
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,
                                         MessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        return template;
    }

    // --- Retry + DLQ recovery ---
    // After 3 failed attempts (with exponential backoff), RepublishMessageRecoverer
    // publishes the message to the DLQ exchange instead of dropping it.

    @Bean
    public RepublishMessageRecoverer messageRecoverer(RabbitTemplate rabbitTemplate) {
        return new RepublishMessageRecoverer(rabbitTemplate, DLQ_EXCHANGE, DLQ_KEY);
    }

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            MessageConverter messageConverter,
            RepublishMessageRecoverer messageRecoverer) {

        var factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(messageConverter);
        factory.setPrefetchCount(1);   // one message in-flight per worker — prevents overload

        // Retry interceptor: 3 attempts, 2s → 4s → 8s backoff
        var retryInterceptor = RetryInterceptorBuilder.stateless()
                .maxAttempts(3)
                .backOffOptions(2_000, 2.0, 10_000)
                .recoverer(messageRecoverer)
                .build();

        factory.setAdviceChain(retryInterceptor);
        return factory;
    }
}
