package com.darkrockstudios.apps.hammer.base.http.synchronizer

import com.darkrockstudios.apps.hammer.base.http.ApiProjectEntity
import com.darkrockstudios.apps.hammer.base.http.ServerEdit

/** [serverEdit] is who last saved the server's copy, when the server says. */
sealed class EntityConflictException(val serverEdit: ServerEdit?) : Exception("Entity conflict") {
	abstract val entity: ApiProjectEntity

	class SceneConflictException(scene: ApiProjectEntity.SceneEntity, serverEdit: ServerEdit? = null) :
		EntityConflictException(serverEdit) {
		override val entity: ApiProjectEntity.SceneEntity = scene
	}

	class NoteConflictException(scene: ApiProjectEntity.NoteEntity, serverEdit: ServerEdit? = null) :
		EntityConflictException(serverEdit) {
		override val entity: ApiProjectEntity.NoteEntity = scene
	}

	class TimelineEventConflictException(scene: ApiProjectEntity.TimelineEventEntity, serverEdit: ServerEdit? = null) :
		EntityConflictException(serverEdit) {
		override val entity: ApiProjectEntity.TimelineEventEntity = scene
	}

	class EncyclopediaEntryConflictException(
		scene: ApiProjectEntity.EncyclopediaEntryEntity,
		serverEdit: ServerEdit? = null,
	) : EntityConflictException(serverEdit) {
		override val entity: ApiProjectEntity.EncyclopediaEntryEntity = scene
	}

	class SceneDraftConflictException(scene: ApiProjectEntity.SceneDraftEntity, serverEdit: ServerEdit? = null) :
		EntityConflictException(serverEdit) {
		override val entity: ApiProjectEntity.SceneDraftEntity = scene
	}

	class ImageConflictException(image: ApiProjectEntity.ImageEntity, serverEdit: ServerEdit? = null) :
		EntityConflictException(serverEdit) {
		override val entity: ApiProjectEntity.ImageEntity = image
	}

	companion object {
		fun fromEntity(entity: ApiProjectEntity, serverEdit: ServerEdit? = null): EntityConflictException {
			return when (entity) {
				is ApiProjectEntity.SceneEntity -> SceneConflictException(entity, serverEdit)
				is ApiProjectEntity.NoteEntity -> NoteConflictException(entity, serverEdit)
				is ApiProjectEntity.TimelineEventEntity -> TimelineEventConflictException(entity, serverEdit)
				is ApiProjectEntity.EncyclopediaEntryEntity -> EncyclopediaEntryConflictException(entity, serverEdit)
				is ApiProjectEntity.SceneDraftEntity -> SceneDraftConflictException(entity, serverEdit)
				is ApiProjectEntity.ImageEntity -> ImageConflictException(entity, serverEdit)
			}
		}
	}
}