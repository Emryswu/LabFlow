package com.arthur.labops.user;

import java.util.UUID;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 平台自己的账号，用作平台为自己生成的记录上的报告人（目前是对账差错工单）。
 *
 * <p>{@code fault_work_orders.reporter_id} 有指向这张表的外键，所以系统生成的工单需要
 * 一行真实记录，而不是一个魔法 id。这个账号创建时就是禁用的，密码哈希是一个从未
 * 记录在任何地方的随机值，所以无法登录：它存在只是为了被引用。
 */
@Component
public class SystemAccountInitializer implements ApplicationRunner {

    public static final String SYSTEM_USERNAME = "system";

    private final PlatformUserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    public SystemAccountInitializer(PlatformUserRepository userRepository, PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (userRepository.existsByUsername(SYSTEM_USERNAME)) {
            return;
        }
        PlatformUser system = new PlatformUser(
                SYSTEM_USERNAME,
                passwordEncoder.encode(UUID.randomUUID().toString()),
                "系统",
                UserRole.ADMIN);
        system.setEnabled(false);
        userRepository.save(system);
    }
}
