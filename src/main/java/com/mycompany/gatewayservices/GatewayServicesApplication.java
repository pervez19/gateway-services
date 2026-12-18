package com.mycompany.gatewayservices;

import com.mycompany.gatewayservices.configuration.RedisHashComponent;
import com.mycompany.gatewayservices.constant.AppConstant;
import com.mycompany.gatewayservices.domain.ApiKey;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.ArrayList;
import java.util.List;

@SpringBootApplication
public class GatewayServicesApplication {

    @Autowired
    RedisHashComponent redisHashComponent;

    public static void main(String[] args) {
        SpringApplication.run(GatewayServicesApplication.class, args);
    }


	// Redis hash "apiKeys": api key -> { key, services: [route ids this key may call] }
    @PostConstruct
    public void initData() {
        List<ApiKey> apiKeys = new ArrayList<>();
        // The web frontend uses this one key for authentication-services and partner-organization-service.
        apiKeys.add(new ApiKey("343C-ED0B-4137-B27E",
                List.of(AppConstant.AUTHENTICATION_SERVICE_KEY, AppConstant.PARTNER_ORGANIZATION_SERVICE_KEY)));
        apiKeys.add(new ApiKey("FA48-EF0C-427E-8CCF", List.of(AppConstant.PRODUCT_SERVICE_KEY)));
        // The two default (development) keys are rewritten at every start, so a service added to a list above
        // reaches an existing Redis too. Other keys in the hash are left alone.
        apiKeys.forEach(k -> redisHashComponent.hashSet(AppConstant.RECORD_KEY, k.getKey(), k));
    }
}
