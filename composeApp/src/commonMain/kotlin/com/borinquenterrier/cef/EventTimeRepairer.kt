package com.borinquenterrier.cef

import kotlinx.datetime.LocalTime

object EventTimeRepairer {
    fun repair(event: Event): Event {
        if (event !is TimeEvent || event.endTime > event.startTime) return event
        val plusHourMins = event.startTime.hour * 60 + event.startTime.minute + 60
        return if (plusHourMins < 24 * 60)
            event.copy(endTime = LocalTime(plusHourMins / 60, plusHourMins % 60))
        else
            DayEvent(
                // The id in particular must survive: updateEvent repairs too, and persists by id.
                id = event.id,
                title = event.title,
                source = event.source,
                category = event.category,
                syncStatus = event.syncStatus,
                updatedAt = event.updatedAt,
                warning = event.warning,
                studyPlanStart = event.studyPlanStart,
                gradeWeight = event.gradeWeight,
                completionStatus = event.completionStatus,
                sourceId = event.sourceId,
                date = event.date,
                recurrence = event.recurrence
            )
    }
}
