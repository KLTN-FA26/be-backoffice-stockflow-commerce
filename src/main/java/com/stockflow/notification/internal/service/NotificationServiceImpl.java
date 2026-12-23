package com.stockflow.notification.internal.service;

import com.stockflow.notification.api.ContractSignOtpMail;
import com.stockflow.notification.api.NotificationService;
import com.stockflow.notification.api.PortalInvitationMail;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
class NotificationServiceImpl implements NotificationService {

    private final NotificationSender sender;

    NotificationServiceImpl(NotificationSender sender) {
        this.sender = sender;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sendPortalInvitation(PortalInvitationMail mail) {
        sender.sendPortalInvitation(mail);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sendPasswordReset(com.stockflow.notification.api.PasswordResetMail mail) {
        sender.sendPasswordReset(mail);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sendContractSignOtp(ContractSignOtpMail mail) {
        sender.sendContractSignOtp(mail);
    }
}
