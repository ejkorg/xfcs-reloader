package com.onsemi.cim.apps.exensio.xfcsreloader.repository;

import com.onsemi.cim.apps.exensio.xfcsreloader.entity.XfcsAuditLog;
import org.springframework.data.jpa.repository.JpaRepository;

public interface XfcsAuditLogRepository extends JpaRepository<XfcsAuditLog, Long> {
}
