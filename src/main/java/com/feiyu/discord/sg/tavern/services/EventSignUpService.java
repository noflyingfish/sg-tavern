package com.feiyu.discord.sg.tavern.services;

import com.feiyu.discord.sg.tavern.entities.EventAttendanceEntity;
import com.feiyu.discord.sg.tavern.entities.EventEntity;
import com.feiyu.discord.sg.tavern.repositories.EventAttendanceRepository;
import com.feiyu.discord.sg.tavern.repositories.EventRepository;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.MessageReference;
import net.dv8tion.jda.api.entities.MessageType;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.awt.Color;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Service
@AllArgsConstructor
public class EventSignUpService {

    private static final String STATUS_ATTENDING = "ATTENDING";
    private static final String STATUS_KIV = "KIV";
    private static final String STATUS_WAITLIST = "WAITLIST";
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' h:mm a");

    private final EventRepository eventRepository;
    private final EventAttendanceRepository attendanceRepository;

    public void createSignUpMessage(String postId, Guild guild) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null || event.getEventDetailMsgId() == null) {
            log.warn("createSignUpMessage: missing event or detail msg for {}", postId);
            return;
        }

        ThreadChannel thread = guild.getThreadChannelById(postId);
        if (thread == null) {
            log.warn("createSignUpMessage: thread not found for {}", postId);
            return;
        }

        MessageEmbed embed = renderEmbed(postId);

        thread.retrieveMessageById(event.getEventDetailMsgId()).queue(detailMsg -> {
            detailMsg.replyEmbeds(embed)
                    .addComponents(buildSignUpActionRow(postId))
                    .queue(signUpMsg -> {
                        signUpMsg.pin().queue();
                        event.setSignUpMsgId(signUpMsg.getId());
                        eventRepository.save(event);
                        log.info("Sign-up form created for {}: msgId={}", postId, signUpMsg.getId());
                    });
        });
    }

    private ActionRow buildSignUpActionRow(String postId) {
        return ActionRow.of(
                Button.success("event:signup:attend:" + postId, "(un)Sign Up"),
                Button.primary("event:signup:reserve:" + postId, "Chope another slot"),
                Button.secondary("event:signup:kiv:" + postId, "KIV"),
                Button.secondary("event:signup:myslots:" + postId, "My Slots"),
                Button.danger("event:signup:manageevent:" + postId, "Manage Event")
        );
    }

    // Re-post the sign-up message at the bottom of the thread as a plain message, delete the
    // old copy and its pin notification, then pin the new copy. Mirrors the EventPromo bump.
    // Returns true when a bump was requested, false when the event is ineligible
    // (not found, no form, already past, or thread missing).
    public boolean bumpSignUpMessage(String postId, Guild guild) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null || event.getSignUpMsgId() == null) return false;

        // Past events already have their form locked (buttons stripped); nothing to bump.
        if (event.getProcessedEventDateTime() != null
                && !event.getProcessedEventDateTime().isAfter(LocalDateTime.now())) return false;

        ThreadChannel thread = guild.getThreadChannelById(postId);
        if (thread == null) return false;

        String oldMsgId = event.getSignUpMsgId();
        MessageEmbed embed = renderEmbed(postId);

        thread.sendMessageEmbeds(embed)
                .addComponents(buildSignUpActionRow(postId))
                .queue(newMsg -> {
                    event.setSignUpMsgId(newMsg.getId());
                    event.setUpdatedOn(LocalDateTime.now());
                    eventRepository.save(event);
                    // Scan for the old form's pin notice before pinning the new form, so the
                    // new notice cannot exist during the scan. Only notices referencing
                    // oldMsgId are removed.
                    thread.getHistoryAfter(oldMsgId, 25).queue(
                            history -> {
                                deleteOldPinNotice(history, oldMsgId);
                                deleteOldForm(thread, postId, oldMsgId);
                                pinNewForm(newMsg, postId);
                            },
                            failure -> {
                                log.debug("Could not scan for the old pin notification of {}: {}",
                                        postId, failure.getMessage());
                                deleteOldForm(thread, postId, oldMsgId);
                                pinNewForm(newMsg, postId);
                            });
                }, failure -> log.warn("Failed to bump sign-up form for {}: {}", postId, failure.getMessage()));
        return true;
    }

    public void bumpAllSignUpMessages(Guild guild) {
        List<EventEntity> managedEvents = eventRepository.findAllByPostStatus("MANAGED");
        int bumped = 0;
        for (EventEntity event : managedEvents) {
            if (bumpSignUpMessage(event.getPostId(), guild)) bumped++;
        }
        log.info("Requested bump for {} of {} managed sign-up form(s)", bumped, managedEvents.size());
    }

    // Deletes the pin notice that announced the old form. The notice references the pinned
    // message id, so only the old form's notice can match.
    private void deleteOldPinNotice(MessageHistory history, String oldMsgId) {
        for (Message message : history.getRetrievedHistory()) {
            if (message.getType() != MessageType.CHANNEL_PINNED_ADD) continue;
            MessageReference reference = message.getMessageReference();
            if (reference != null && oldMsgId.equals(reference.getMessageId())) {
                message.delete().queue(
                        null,
                        failure -> log.debug("Old pin notification for {} was already deleted: {}",
                                oldMsgId, failure.getMessage()));
            }
        }
    }

    private void pinNewForm(Message newMsg, String postId) {
        newMsg.pin().queue(
                null,
                failure -> log.warn("Failed to pin bumped sign-up form for {}: {}",
                        postId, failure.getMessage()));
        log.info("Bumped sign-up form for postId : {}, messageId : {}", postId, newMsg.getId());
    }

    // Delete by id: fetching the old message isn't needed, and it may already have been
    // removed by hand (UNKNOWN_MESSAGE is expected and harmless).
    private void deleteOldForm(ThreadChannel thread, String postId, String oldMsgId) {
        thread.deleteMessageById(oldMsgId).queue(
                null,
                failure -> {
                    if (failure instanceof ErrorResponseException ex
                            && ex.getErrorResponse() == ErrorResponse.UNKNOWN_MESSAGE) {
                        log.debug("Old sign-up form for {} was already deleted", postId);
                    } else {
                        log.warn("Failed to delete old sign-up form for {}: {}", postId, failure.getMessage());
                    }
                });
    }

    public List<EventAttendanceEntity> getUserSlots(String postId, String userId) {
        return attendanceRepository.findAllByPostIdAndUserId(postId, userId);
    }

    public EventAttendanceEntity getSlotById(Long attendanceId) {
        return attendanceRepository.findById(attendanceId).orElse(null);
    }

    public List<EventAttendanceEntity> getAllAttendees(String postId) {
        return attendanceRepository.findAllByPostId(postId);
    }

    @Transactional
    public boolean editSlotDisplayName(Long attendanceId, String displayName) {
        var slot = attendanceRepository.findById(attendanceId);
        if (slot.isPresent()) {
            slot.get().setDisplayName(displayName);
            attendanceRepository.save(slot.get());
            log.info("Updated display name : {}", slot);
            return true;
        }
        return false;
    }

    @Transactional
    public EventAttendanceEntity removeSlot(Long attendanceId) {
        EventAttendanceEntity slot = attendanceRepository.findById(attendanceId).orElse(null);
        if (slot == null) return null;
        attendanceRepository.deleteById(attendanceId);
        attendanceRepository.flush();
        log.info("Removed from event : {}", slot);
        return slot;
    }

    @Transactional
    public String promoteSlot(Long attendanceId) {
        EventAttendanceEntity slot = attendanceRepository.findById(attendanceId).orElse(null);
        if (slot == null) return "NOT_FOUND";
        if (STATUS_ATTENDING.equals(slot.getStatus())) return "ALREADY_ATTENDING";
        if (isAttendingFull(slot.getPostId())) return "FULL";
        slot.setStatus(STATUS_ATTENDING);
        attendanceRepository.save(slot);
        log.info("Waitlist to Attending : {}", slot);
        return "PROMOTED";
    }

    // "Chope another slot": first click = the user's own sign-up (delegates to signUp);
    // subsequent clicks reserve an extra slot for a friend ("+1").
    @Transactional
    public String reserveSlot(String postId, String userId, String displayName) {
        boolean hasMainSlot = attendanceRepository
                .findByPostIdAndUserIdAndIsMain(postId, userId, true)
                .isPresent();
        if (!hasMainSlot) {
            return signUp(postId, userId, displayName);
        }

        boolean full = isAttendingFull(postId);
        String status = full ? STATUS_WAITLIST : STATUS_ATTENDING;
        EventAttendanceEntity entity = EventAttendanceEntity.builder()
                .postId(postId)
                .userId(userId)
                .displayName(displayName + " +1")
                .status(status)
                .isMain(false)
                .createdOn(LocalDateTime.now())
                .build();
        attendanceRepository.save(entity);
        log.info("User : {} - reserved slot '{}' [{}] for event : {}", userId, entity.getDisplayName(), status, postId);
        return status;
    }

    // Bidirectional Add/Remove depending on current state
    @Transactional
    public String signUp(String postId, String userId, String displayName) {
        var existing = attendanceRepository.findByPostIdAndUserIdAndIsMain(postId, userId, true);
        boolean full = isAttendingFull(postId);
        log.info("event is full : {}", full);

        // WITHDRAW from attending (main slot only)
        if (existing.isPresent() && STATUS_ATTENDING.equals(existing.get().getStatus())) {
            removeSlot(existing.get().getId());
            return "WITHDRAWN";
        }

        // WITHDRAW from waitlist (main slot only)
        if (existing.isPresent() && STATUS_WAITLIST.equals(existing.get().getStatus())) {
            removeSlot(existing.get().getId());
            return "WAITLIST_REMOVED";
        }

        // KIV to ATTENDING / WAITLIST (main slot only)
        if (existing.isPresent() && STATUS_KIV.equals(existing.get().getStatus())) {
            EventAttendanceEntity ea = existing.get();
            ea.setStatus(full ? STATUS_WAITLIST : STATUS_ATTENDING);
            ea.setDisplayName(displayName);
            ea.setCreatedOn(LocalDateTime.now());
            attendanceRepository.save(ea);
            log.info("User : {} - {} attending event : {}", userId, ea.getStatus(), postId);
            return ea.getStatus();
        }

        // New sign-up
        String status = full ? STATUS_WAITLIST : STATUS_ATTENDING;
        EventAttendanceEntity entity = EventAttendanceEntity.builder()
                .postId(postId)
                .userId(userId)
                .displayName(displayName)
                .status(status)
                .isMain(true)
                .createdOn(LocalDateTime.now())
                .build();
        attendanceRepository.save(entity);
        log.info("User : {} - {} event : {}", userId, status, postId);
        return status;
    }

    @Transactional
    public String kiv(String postId, String userId, String displayName) {
        var existing = attendanceRepository.findByPostIdAndUserId(postId, userId);

        // REMOVE KIV
        if (existing.isPresent() && STATUS_KIV.equals(existing.get().getStatus())) {
            removeSlot(existing.get().getId());
            return "KIV_REMOVED";
        }

        // ATTENDING to KIV
        if (existing.isPresent() && STATUS_ATTENDING.equals(existing.get().getStatus())) {
            EventAttendanceEntity ea = existing.get();
            ea.setStatus(STATUS_KIV);
            ea.setDisplayName(displayName);
            ea.setCreatedOn(LocalDateTime.now());
            attendanceRepository.save(ea);
            log.info("User : {} - kiv event : {}", userId, postId);
            return "KIV";
        }

        // WAITLIST to KIV
        if (existing.isPresent() && STATUS_WAITLIST.equals(existing.get().getStatus())) {
            EventAttendanceEntity ea = existing.get();
            ea.setStatus(STATUS_KIV);
            ea.setDisplayName(displayName);
            ea.setCreatedOn(LocalDateTime.now());
            attendanceRepository.save(ea);
            log.info("User : {} - kiv event (from waitlist) : {}", userId, postId);
            return "KIV";
        }

        // New KIV
        EventAttendanceEntity entity = EventAttendanceEntity.builder()
                .postId(postId)
                .userId(userId)
                .displayName(displayName)
                .status(STATUS_KIV)
                .isMain(true)
                .createdOn(LocalDateTime.now())
                .build();
        attendanceRepository.save(entity);
        log.info("User : {} - kiv event : {}", userId, postId);
        return "KIV";
    }

    @Transactional
    public void setCap(String postId, int cap) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if(event != null){
            event.setMaxCap(cap <= 0 ? null : cap);
            eventRepository.save(event);
            log.info("postId : {}, set maxcap : {}", postId, cap);
        } else {
            log.error("PostId : {} not detected at setCap", postId);
        }
       
    }

    public String detectRebalanceType(String postId) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null) return "NONE";

        List<EventAttendanceEntity> all = attendanceRepository.findAllByPostId(postId);
        long attendingCount = all.stream().filter(a -> STATUS_ATTENDING.equals(a.getStatus())).count();
        Integer maxCap = event.getMaxCap();

        if (maxCap != null && maxCap > 0 && attendingCount > maxCap) {
            return "DEMOTE";
        }
        return "NONE";
    }

    @Transactional
    public List<String> applyRebalance(String postId) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null) return List.of();

        List<EventAttendanceEntity> all = attendanceRepository.findAllByPostId(postId);
        long attendingCount = all.stream().filter(a -> STATUS_ATTENDING.equals(a.getStatus())).count();
        Integer maxCap = event.getMaxCap();

        if (maxCap != null && maxCap > 0 && attendingCount > maxCap) {
            long excess = attendingCount - maxCap;
            List<EventAttendanceEntity> attending = attendanceRepository
                    .findByPostIdAndStatusOrderByCreatedOnDesc(postId, STATUS_ATTENDING);
            List<EventAttendanceEntity> toDemote = attending.subList(0, (int) excess);
            toDemote.forEach(r -> r.setStatus(STATUS_WAITLIST));
            attendanceRepository.saveAll(toDemote);
            List<String> demotedIds = toDemote.stream().map(EventAttendanceEntity::getUserId).toList();
            log.info("Demoted {} users to waitlist for postId: {}", toDemote.size(), postId);
            return demotedIds;
        }

        return List.of();
    }

    private boolean isAttendingFull(String postId) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null || event.getMaxCap() == null || event.getMaxCap() <= 0) {
            return false;
        }
        List<EventAttendanceEntity> all = attendanceRepository.findAllByPostId(postId);
        long attendingCount = all.stream()
                .filter(a -> STATUS_ATTENDING.equals(a.getStatus()))
                .count();
        return attendingCount >= event.getMaxCap();
    }

    public MessageEmbed renderEmbed(String postId) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null) return new EmbedBuilder().setDescription("Event not found.").build();

        List<EventAttendanceEntity> attendees = attendanceRepository.findAllByPostId(postId);
        List<EventAttendanceEntity> attending = attendees.stream()
                .filter(a -> STATUS_ATTENDING.equals(a.getStatus())).collect(Collectors.toList());
        List<EventAttendanceEntity> kivList = attendees.stream()
                .filter(a -> STATUS_KIV.equals(a.getStatus())).collect(Collectors.toList());
        List<EventAttendanceEntity> waitList = attendees.stream()
                .filter(a -> STATUS_WAITLIST.equals(a.getStatus()))
                .sorted(Comparator.comparing(EventAttendanceEntity::getCreatedOn))
                .collect(Collectors.toList());

        StringBuilder sb = new StringBuilder();
        sb.append(event.getProcessedEventLocation() != null ? event.getProcessedEventLocation() : "—");
        sb.append("\n");
        sb.append(event.getProcessedEventDateTime() != null ? event.getProcessedEventDateTime().format(DATE_FMT) : "—");

        EmbedBuilder embed = new EmbedBuilder()
                .setTitle(event.getProcessedEventName() != null ? event.getProcessedEventName() : "Event Sign-Up")
                .setDescription(sb.toString());

        String attendingTitle = "Attending (" + attending.size() + ")";
        if (event.getMaxCap() != null && event.getMaxCap() > 0) {
            attendingTitle = "Attending (" + attending.size() + "/" + event.getMaxCap() + ")";
        }
        embed.addField(attendingTitle,
                attending.isEmpty() ? "—" : attending.stream().map(a -> "• " + a.getDisplayName() + " - <@" + a.getUserId() + ">").collect(Collectors.joining("\n")),
                false);

        if(!kivList.isEmpty()) {
            embed.addField("KIV (" + kivList.size() + ")",
                    kivList.stream().map(a -> "• " + a.getDisplayName() + " - <@" + a.getUserId() + ">").collect(Collectors.joining("\n")),
                    false);
        }
        if(!waitList.isEmpty()) {
            embed.addField("Waitlist (" + waitList.size() + ")",
                    waitList.stream().map(a -> "• " + a.getDisplayName() + " - <@" + a.getUserId() + ">").collect(Collectors.joining("\n")),
                    false);
        }

        embed.setColor(Color.GREEN);
        return embed.build();
    }

    public void refreshSignUpMessage(String postId, Guild guild) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null || event.getSignUpMsgId() == null) return;

        ThreadChannel thread = guild.getThreadChannelById(postId);
        if (thread == null) return;

        MessageEmbed embed = renderEmbed(postId);

        thread.retrieveMessageById(event.getSignUpMsgId()).queue(msg -> {
            msg.editMessageEmbeds(embed).queue();
        }, failure -> {
            log.warn("Failed to refresh sign-up message for {}: {}", postId, failure.getMessage());
        });
    }

    // Strip the interaction buttons from the sign-up message (e.g. after the event ends),
    // keeping the message and its embed intact as a record of who attended.
    public void removeSignUpButtons(String postId, Guild guild) {
        EventEntity event = eventRepository.findTopByPostId(postId).orElse(null);
        if (event == null || event.getSignUpMsgId() == null) return;

        ThreadChannel thread = guild.getThreadChannelById(postId);
        if (thread == null) return;

        Message msg = thread.retrieveMessageById(event.getSignUpMsgId()).complete();
        if (msg != null) {
            msg.editMessageEmbeds(msg.getEmbeds()).setComponents(List.of()).queue();
        }
    }
}
