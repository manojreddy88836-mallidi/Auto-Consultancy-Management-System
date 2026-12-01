package com.autoconsultancy.service;

import com.autoconsultancy.dto.request.CreateWorkerRequest;
import com.autoconsultancy.dto.response.WorkerDashboardStats;
import com.autoconsultancy.entity.Application;
import com.autoconsultancy.entity.User;
import com.autoconsultancy.entity.Worker;
import com.autoconsultancy.entity.WorkerAssignment;
import com.autoconsultancy.entity.WorkerTask;
import com.autoconsultancy.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class WorkerService {

    private final WorkerRepository workerRepository;
    private final UserRepository userRepository;
    private final ApplicationRepository applicationRepository;
    private final DocumentRepository documentRepository;
    private final WorkerTaskRepository workerTaskRepository;
    private final MongoTemplate mongoTemplate;

    @Transactional(readOnly = true)
    public Worker getProfile(String email) {
        User user = userRepository.findByEmail(email).orElseThrow();
        return workerRepository.findById(user.getId()).orElseThrow();
    }

    @Transactional
    public Worker updateProfile(String email, CreateWorkerRequest request) {
        Worker worker = getProfile(email);
        User user = worker.getUser();
        user.setPhone(request.getPhone());
        userRepository.save(user);
        return workerRepository.save(worker); // L6 fix: persist worker document
    }

    @Transactional(readOnly = true)
    public WorkerDashboardStats getDashboardStats(String email) {
        User user = userRepository.findByEmail(email).orElseThrow();
        Long userId = user.getId();

        // Resolve assignments specifically for this worker via worker.$id @DBRef
        Query waQuery = new Query(Criteria.where("worker.$id").is(userId).and("active").is(true));
        List<Long> assignedAppIds = mongoTemplate.find(waQuery, WorkerAssignment.class).stream()
                .map(WorkerAssignment::getApplication)
                .filter(Objects::nonNull)
                .map(Application::getId)
                .distinct()
                .collect(Collectors.toList());

        long totalAssigned = 0;
        long pendingVerification = 0;
        long completed = 0;
        if (!assignedAppIds.isEmpty()) {
            totalAssigned = assignedAppIds.size();
            for (Application app : applicationRepository.findAllById(assignedAppIds)) {
                if (app.getStatus() == Application.ApplicationStatus.DOCUMENT_VERIFICATION
                        || app.getStatus() == Application.ApplicationStatus.FINANCE_VERIFICATION) {
                    pendingVerification++;
                } else if (app.getStatus() == Application.ApplicationStatus.COMPLETED) {
                    completed++;
                }
            }
        }
        long documentsToReview = documentRepository.countByStatus("UNDER_REVIEW");
        long financeToVerify   = pendingVerification;

        Long wid = userId;
        long totalTasks    = workerTaskRepository.countByWorkerIdAndStatus(wid, WorkerTask.TaskStatus.ASSIGNED)
                           + workerTaskRepository.countByWorkerIdAndStatus(wid, WorkerTask.TaskStatus.IN_PROGRESS);
        long tasksPending  = workerTaskRepository.countByWorkerIdAndStatus(wid, WorkerTask.TaskStatus.ASSIGNED);
        long tasksInProg   = workerTaskRepository.countByWorkerIdAndStatus(wid, WorkerTask.TaskStatus.IN_PROGRESS);
        long tasksDone     = workerTaskRepository.countByWorkerIdAndStatus(wid, WorkerTask.TaskStatus.COMPLETED)
                           + workerTaskRepository.countByWorkerIdAndStatus(wid, WorkerTask.TaskStatus.PAYMENT_COLLECTED)
                           + workerTaskRepository.countByWorkerIdAndStatus(wid, WorkerTask.TaskStatus.BIKE_RECOVERED);
        long repair        = workerTaskRepository.countByWorkerIdAndTaskType(wid, WorkerTask.TaskType.REPAIR);
        long collection    = workerTaskRepository.countByWorkerIdAndTaskType(wid, WorkerTask.TaskType.COLLECTION);
        long visit         = workerTaskRepository.countByWorkerIdAndTaskType(wid, WorkerTask.TaskType.VISIT);
        long recovery      = workerTaskRepository.countByWorkerIdAndTaskType(wid, WorkerTask.TaskType.RECOVERY);

        return WorkerDashboardStats.builder()
                .totalAssigned(totalAssigned)
                .pendingVerification(pendingVerification)
                .completedApplications(completed)
                .documentsToReview(documentsToReview)
                .financeToVerify(financeToVerify)
                .totalTasks(totalTasks)
                .tasksPending(tasksPending)
                .tasksInProgress(tasksInProg)
                .tasksCompleted(tasksDone)
                .repairJobs(repair)
                .collectionTasks(collection)
                .visitTasks(visit)
                .recoveryTasks(recovery)
                .build();
    }
}
