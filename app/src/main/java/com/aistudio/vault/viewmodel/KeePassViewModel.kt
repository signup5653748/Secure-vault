package com.aistudio.vault.viewmodel

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aistudio.vault.data.KeePassHelper
import com.aistudio.vault.data.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.keemobile.kotpass.database.getGroup
import app.keemobile.kotpass.models.CustomDataValue
import app.keemobile.kotpass.constants.PredefinedIcon
import java.util.UUID
import app.keemobile.kotpass.database.modifiers.modifyGroup
import app.keemobile.kotpass.models.Entry
import app.keemobile.kotpass.models.EntryFields
import app.keemobile.kotpass.models.EntryValue
import app.keemobile.kotpass.database.encode
import app.keemobile.kotpass.cryptography.EncryptedValue
import app.keemobile.kotpass.constants.BasicField
import app.keemobile.kotpass.models.Group
import app.keemobile.kotpass.database.KeePassDatabase
import com.aistudio.vault.ui.GroupDestination

class KeePassViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application.applicationContext
    val settings = SettingsRepository(context)
    private var currentMasterPassword: String? = null
    private var groupByIdMap: Map<UUID, Group> = emptyMap()
    private var parentUuidMap: Map<UUID, UUID> = emptyMap()
    private var allEntriesCache: List<Entry> = emptyList()

    private fun rebuildLookupMaps(db: KeePassDatabase) {
        val groups = mutableMapOf<UUID, Group>()
        val parents = mutableMapOf<UUID, UUID>()

        fun traverse(group: Group) {
            groups[group.uuid] = group
            for (entry in group.entries) {
                parents[entry.uuid] = group.uuid
            }
            for (subGroup in group.groups) {
                parents[subGroup.uuid] = group.uuid
                traverse(subGroup)
            }
        }

        traverse(db.content.group)
        groupByIdMap = groups
        parentUuidMap = parents
    }

    private fun rebuildAllEntriesCache(db: KeePassDatabase) {
        val list = mutableListOf<Entry>()
        fun traverse(group: Group) {
            list.addAll(group.entries)
            for (subGroup in group.groups) {
                traverse(subGroup)
            }
        }
        traverse(db.content.group)
        allEntriesCache = list
    }
    
    fun setEnableBiometrics(enabled: Boolean) {
        settings.setEnableBiometrics(enabled)
        if (enabled) {
            currentMasterPassword?.let { com.aistudio.vault.data.CryptoHelper.savePassword(context, it) }
        } else {
            com.aistudio.vault.data.CryptoHelper.clearPassword(context)
        }
    }

    private val _dbUri = MutableStateFlow<Uri?>(null)
    val dbUri: StateFlow<Uri?> = _dbUri
    
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    fun getDatabaseDisplayName(): String {
        val uri = _dbUri.value ?: return "No Database"
        try {
            val cursor = context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1) {
                        val displayName = it.getString(nameIndex)
                        if (!displayName.isNullOrBlank()) {
                            return displayName
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Fall back to URI path segment if provider query fails
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Unknown"
    }

    private val _database = MutableStateFlow<KeePassDatabase?>(null)
    val database: StateFlow<KeePassDatabase?> = _database.asStateFlow()

    private val _hasUnsavedChanges = MutableStateFlow(false)
    val hasUnsavedChanges: StateFlow<Boolean> = _hasUnsavedChanges.asStateFlow()

    private val _currentGroup = MutableStateFlow<Group?>(null)
    val currentGroup: StateFlow<Group?> = _currentGroup.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<app.keemobile.kotpass.models.Entry>>(emptyList())
    val searchResults: StateFlow<List<app.keemobile.kotpass.models.Entry>> = _searchResults.asStateFlow()

    private var searchJob: Job? = null

    @OptIn(FlowPreview::class)
    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        searchJob?.cancel()
        if (query.isEmpty()) {
            _searchResults.value = emptyList()
        } else {
            searchJob = viewModelScope.launch(Dispatchers.Default) {
                flowOf(query).debounce(300).collectLatest { q ->
                    if (_database.value != null) {
                        _searchResults.value = allEntriesCache.filter {
                            val title = it[BasicField.Title]?.content ?: ""
                            val user = it[BasicField.UserName]?.content ?: ""
                            val url = it[BasicField.Url]?.content ?: ""
                            title.contains(q, ignoreCase = true) || user.contains(q, ignoreCase = true) || url.contains(q, ignoreCase = true)
                        }
                    }
                }
            }
        }
    }


    private val _currentEntry = MutableStateFlow<Entry?>(null)
    val currentEntry: StateFlow<Entry?> = _currentEntry.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    init {
        checkExistingUri()
    }

    private fun checkExistingUri() {
        settings.databaseUri.value?.let { uriString ->
            val uri = Uri.parse(uriString)
            _dbUri.value = uri
            // Re-acquire persistable URI permission on app restart.
            // The permission from takePersistableUriPermission() should survive restarts,
            // but many document providers don't honor it reliably. Attempting to re-take
            // the permission is a no-op if we already have it, and restores access if lost.
            try {
                val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, takeFlags)
            } catch (e: SecurityException) {
                // Persistable permission was revoked or never granted (common with cloud providers).
                // Clear the stale URI so the user is prompted to re-select the file.
                _dbUri.value = null
                settings.setDatabaseUri(null)
                _error.value = "Permission to access the saved database was lost. Please re-select the file."
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun getMasterPassword(): String {
        return currentMasterPassword ?: com.aistudio.vault.data.CryptoHelper.getPassword(context) ?: ""
    }

    fun unlockWithSavedPassword() {
        viewModelScope.launch(Dispatchers.IO) {
            val savedPass = com.aistudio.vault.data.CryptoHelper.getPassword(context)
            if (savedPass != null) {
                withContext(Dispatchers.Main) {
                    unlockDatabase(savedPass)
                }
            }
        }
    }

    fun importFile(uri: Uri) {
        com.aistudio.vault.data.CryptoHelper.clearPassword(context)
        currentMasterPassword = null
        _database.value = null
        groupByIdMap = emptyMap()
        parentUuidMap = emptyMap()
        allEntriesCache = emptyList()
        _currentGroup.value = null
        _currentEntry.value = null

        // Try to make the URI permission persistable so the file can be re-opened
        // on a later launch. This requires the original grant to include
        // FLAG_GRANT_PERSISTABLE_URI_PERMISSION (not guaranteed with OpenDocument).
        // If it fails, we still keep the URI in memory for the current session,
        // but we don't persist it to settings to avoid restoring a stale URI later.
        val persistable = if (uri.scheme == "file") {
            // file:// URIs need no permission grant
            true
        } else {
            try {
                val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, takeFlags)
                true
            } catch (e: SecurityException) {
                // Provider refuses to make the permission persistable (common with cloud providers).
                // Keep the URI for this session only; don't save to settings.
                _error.value = "App does not have persistent permission to access this file. It will work for this session only."
                false
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }
        }

        _dbUri.value = uri
        if (persistable) {
            settings.setDatabaseUri(uri.toString())
            _error.value = null  // Only clear error on success
        } else {
            // Clear any previously saved URI since this one won't survive a restart
            settings.setDatabaseUri(null)
            // Keep the error message visible to user
        }
    }

    fun unlockDatabase(password: String) {
        viewModelScope.launch {
            _isLoading.value = true
            val uri = _dbUri.value
            if (uri != null) {
                try {
                    val db = KeePassHelper.loadDatabase(context, uri, password)
                    if (db != null) {
                        _database.value = db
                        rebuildLookupMaps(db)
                        rebuildAllEntriesCache(db)
                        _currentGroup.value = db.content.group
                        _error.value = null
                        currentMasterPassword = password
                        if (settings.enableBiometrics.value) {
                            com.aistudio.vault.data.CryptoHelper.savePassword(context, password)
                        }
                    } else {
                        _error.value = "Failed to unlock database. Incorrect password or invalid file."
                    }
                } catch (e: SecurityException) {
                    // Permission lost - URI is no longer accessible.
                    // This commonly happens after app restart when persistable permission wasn't retained.
                    _error.value = "Permission to access the database file was lost. Please re-select the file."
                } catch (e: Exception) {
                    _error.value = "Unable to open database: ${e.message ?: "unknown error"}"
                } finally {
                    _isLoading.value = false
                }
            } else {
                _error.value = "No database file selected."
                _isLoading.value = false
            }
        }
    }

    fun createDatabase(uri: Uri, password: String, onComplete: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            // Try to make the URI permission persistable for future launches
            val persistable = if (uri.scheme == "file") {
                true
            } else {
                try {
                    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    context.contentResolver.takePersistableUriPermission(uri, takeFlags)
                    true
                } catch (e: SecurityException) {
                    _error.value = "App does not have persistent permission to access this file. It will work for this session only."
                    false
                } catch (e: Exception) {
                    e.printStackTrace()
                    false
                }
            }
            
            val (success, errorMsg) = KeePassHelper.createNewDatabase(context, uri, password)
            if (success) {
                _dbUri.value = uri
                if (persistable) {
                    settings.setDatabaseUri(uri.toString())
                } else {
                    settings.setDatabaseUri(null)
                }
                
                try {
                    val db = KeePassHelper.loadDatabase(context, uri, password)
                    if (db != null) {
                        _database.value = db
                        rebuildLookupMaps(db)
                        rebuildAllEntriesCache(db)
                        _currentGroup.value = db.content.group
                        _error.value = null
                        currentMasterPassword = password
                        if (settings.enableBiometrics.value) {
                            com.aistudio.vault.data.CryptoHelper.savePassword(context, password)
                        }
                    } else {
                        _error.value = "Failed to unlock database after creation."
                    }
                } catch (e: SecurityException) {
                    _error.value = "Permission to access the database file was lost. Please re-select the file."
                } catch (e: Exception) {
                    _error.value = "Unable to access the newly created database: ${e.message ?: "unknown error"}"
                }
            }
            onComplete(success, errorMsg)
        }
    }

    fun selectGroup(group: Group) {
        _currentGroup.value = group
    }

    fun navigateUp() {
        val currentGroupUuid = _currentGroup.value?.uuid ?: return
        val parent = _database.value?.getGroup { it.uuid == currentGroupUuid }?.first
        if (parent != null) {
            _currentGroup.value = parent
        }
    }

        private val _selectedTemplate = MutableStateFlow<Entry?>(null)
    val selectedTemplate = _selectedTemplate.asStateFlow()

    fun selectTemplateForNewEntry(template: Entry?) {
        _selectedTemplate.value = template
    }

    fun selectEntry(entry: Entry) {
        _currentEntry.value = entry
    }

    fun clearError() {
        _error.value = null
    }
    
    

    fun updateGroup(group: app.keemobile.kotpass.models.Group, name: String, iconName: String, color: String) {
        val currentDb = _database.value ?: return
        val currentGroup = _currentGroup.value ?: return
        val parentUuid = findParentGroupUuidForGroup(currentDb.content.group, group.uuid) ?: return
        val icon = try {
            app.keemobile.kotpass.constants.PredefinedIcon.valueOf(iconName)
        } catch (e: Exception) {
            app.keemobile.kotpass.constants.PredefinedIcon.Folder
        }
        val updatedGroup = group.copy(
            name = name,
            icon = icon,
            customData = group.customData.toMutableMap().apply {
                put("ThemeColor", app.keemobile.kotpass.models.CustomDataValue(color))
            }
        )
        viewModelScope.launch(Dispatchers.Default) {
            val updatedDb = currentDb.modifyGroup(parentUuid) {
                copy(groups = groups.filter { it.uuid != group.uuid } + updatedGroup)
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                if (_currentGroup.value?.uuid == parentUuid) {
                    _currentGroup.value = _currentGroup.value?.copy(groups = _currentGroup.value!!.groups.filter { it.uuid != group.uuid } + updatedGroup)
                } else if (_currentGroup.value?.uuid == group.uuid) {
                    _currentGroup.value = updatedGroup
                } else {
                    _currentGroup.value = findGroupById(updatedDb.content.group, _currentGroup.value!!.uuid) ?: updatedDb.content.group
                }
                _hasUnsavedChanges.value = true
            }
        }
    }

    fun createGroup(name: String, iconName: String, color: String) {
        val currentDb = _database.value ?: return
        val currentGroup = _currentGroup.value ?: return

        val icon = try {
            PredefinedIcon.valueOf(iconName)
        } catch (e: Exception) {
            PredefinedIcon.Folder
        }

        val newGroup = Group(
            uuid = UUID.randomUUID(),
            name = name,
            icon = icon,
            customData = mapOf("ThemeColor" to CustomDataValue(color))
        )

        viewModelScope.launch(Dispatchers.Default) {
            val updatedDb = currentDb.modifyGroup(currentGroup.uuid) {
                copy(groups = groups + newGroup)
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                _hasUnsavedChanges.value = true
                val newCurrentGroup = if (updatedDb.content.group.uuid == currentGroup.uuid) updatedDb.content.group else updatedDb.getGroup { it.uuid == currentGroup.uuid }?.second
                if (newCurrentGroup != null) {
                    _currentGroup.value = newCurrentGroup
                }
            }
        }
    }

    fun createEntry(
        title: String,
        username: String?,
        pass: String?,
        url: String?,
        notes: String?,
        iconName: String,
        color: String,
        customFields: List<com.aistudio.vault.ui.CustomFieldData>,
        tags: List<String> = emptyList()
    ) {
        val currentDb = _database.value ?: return
        val currentGroup = _currentGroup.value ?: return
        
        val icon = try {
            PredefinedIcon.valueOf(iconName)
        } catch (e: Exception) {
            PredefinedIcon.Key
        }
        
        val fieldsMap = mutableMapOf<String, EntryValue>()
        fieldsMap[BasicField.Title()] = EntryValue.Plain(title)
        if (username != null) fieldsMap[BasicField.UserName()] = EntryValue.Plain(username)
        if (pass != null) fieldsMap[BasicField.Password()] = EntryValue.Encrypted(EncryptedValue.fromString(pass))
        if (url != null) fieldsMap[BasicField.Url()] = EntryValue.Plain(url)
        if (notes != null) fieldsMap[BasicField.Notes()] = EntryValue.Plain(notes)
        
        for (field in customFields) {
            if (field.isHidden) {
                fieldsMap[field.name] = EntryValue.Encrypted(EncryptedValue.fromString(field.value))
            } else {
                fieldsMap[field.name] = EntryValue.Plain(field.value)
            }
        }

        val newEntry = Entry(
            uuid = UUID.randomUUID(),
            icon = icon,
            tags = tags,
            backgroundColor = color, foregroundColor = "#FFFFFF",
            customData = mapOf("ThemeColor" to CustomDataValue(color)) + customFields.associate { "ShowCopyButton_${it.name}" to CustomDataValue(it.showCopyButton.toString()) },
            fields = EntryFields(fieldsMap)
        )
        viewModelScope.launch(Dispatchers.Default) {
            val updatedDb = currentDb.modifyGroup(currentGroup.uuid) {
                copy(entries = entries + newEntry)
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                val newCurrentGroup = if (updatedDb.content.group.uuid == currentGroup.uuid) updatedDb.content.group else updatedDb.getGroup { it.uuid == currentGroup.uuid }?.second
                if (newCurrentGroup != null) {
                    _currentGroup.value = newCurrentGroup
                }
                _hasUnsavedChanges.value = true
            }
        }
    }

    
    suspend fun getOrCreateTemplatesGroup(): app.keemobile.kotpass.models.Group {
        val db = _database.value ?: throw IllegalStateException("Database not loaded")
        var templatesGroup = db.content.group.groups.find { it.name == "Templates" }
        
        if (templatesGroup == null) {
            val predefinedTemplates = listOf(
                Entry(
                    uuid = java.util.UUID.randomUUID(),
                    icon = app.keemobile.kotpass.constants.PredefinedIcon.Email,
                    customData = mapOf("ThemeColor" to app.keemobile.kotpass.models.CustomDataValue("Red")),
                    fields = EntryFields(mutableMapOf(
                        BasicField.Title() to EntryValue.Plain("Gmail"),
                        BasicField.UserName() to EntryValue.Plain(""),
                        BasicField.Password() to EntryValue.Encrypted(EncryptedValue.fromString("")),
                        BasicField.Url() to EntryValue.Plain("https://mail.google.com")
                    ))
                ),
                Entry(
                    uuid = java.util.UUID.randomUUID(),
                    icon = app.keemobile.kotpass.constants.PredefinedIcon.NetworkServer,
                    customData = mapOf("ThemeColor" to app.keemobile.kotpass.models.CustomDataValue("Blue")),
                    fields = EntryFields(mutableMapOf(
                        BasicField.Title() to EntryValue.Plain("Facebook"),
                        BasicField.UserName() to EntryValue.Plain(""),
                        BasicField.Password() to EntryValue.Encrypted(EncryptedValue.fromString("")),
                        BasicField.Url() to EntryValue.Plain("https://facebook.com")
                    ))
                ),
                Entry(
                    uuid = java.util.UUID.randomUUID(),
                    icon = app.keemobile.kotpass.constants.PredefinedIcon.World,
                    customData = mapOf("ThemeColor" to app.keemobile.kotpass.models.CustomDataValue("Cyan")),
                    fields = EntryFields(mutableMapOf(
                        BasicField.Title() to EntryValue.Plain("Twitter"),
                        BasicField.UserName() to EntryValue.Plain(""),
                        BasicField.Password() to EntryValue.Encrypted(EncryptedValue.fromString("")),
                        BasicField.Url() to EntryValue.Plain("https://twitter.com")
                    ))
                ),
                Entry(
                    uuid = java.util.UUID.randomUUID(),
                    icon = app.keemobile.kotpass.constants.PredefinedIcon.Money,
                    customData = mapOf(
                        "ThemeColor" to app.keemobile.kotpass.models.CustomDataValue("Green"),
                        "Hide_Url" to app.keemobile.kotpass.models.CustomDataValue("true"),
                        "Hide_UserName" to app.keemobile.kotpass.models.CustomDataValue("true"),
                        "Hide_Password" to app.keemobile.kotpass.models.CustomDataValue("true"),
                        "Hide_Notes" to app.keemobile.kotpass.models.CustomDataValue("true")
                    ),
                    fields = EntryFields(mutableMapOf(
                        BasicField.Title() to EntryValue.Plain("Bank Account"),
                        BasicField.UserName() to EntryValue.Plain(""),
                        BasicField.Password() to EntryValue.Encrypted(EncryptedValue.fromString("")),
                        BasicField.Url() to EntryValue.Plain(""),
                        BasicField.Notes() to EntryValue.Plain(""),
                        "Account Number" to EntryValue.Encrypted(EncryptedValue.fromString("")),
                        "Routing Number" to EntryValue.Encrypted(EncryptedValue.fromString("")),
                        "Bank Name" to EntryValue.Plain("")
                    ))
                ),
                Entry(
                    uuid = java.util.UUID.randomUUID(),
                    icon = app.keemobile.kotpass.constants.PredefinedIcon.Note,
                    fields = EntryFields(mutableMapOf(
                        BasicField.Title() to EntryValue.Plain("Note"),
                        BasicField.UserName() to EntryValue.Plain(""),
                        BasicField.Password() to EntryValue.Encrypted(EncryptedValue.fromString("")),
                        BasicField.Url() to EntryValue.Plain(""),
                        BasicField.Notes() to EntryValue.Plain("")
                    )),
                    customData = mapOf(
                        "TemplateType" to app.keemobile.kotpass.models.CustomDataValue("Note"), 
                        "ThemeColor" to app.keemobile.kotpass.models.CustomDataValue("Yellow"),
                        "Hide_UserName" to app.keemobile.kotpass.models.CustomDataValue("true"),
                        "Hide_Password" to app.keemobile.kotpass.models.CustomDataValue("true"),
                        "Hide_Url" to app.keemobile.kotpass.models.CustomDataValue("true")
                    )
                )
            )

            templatesGroup = app.keemobile.kotpass.models.Group(
                uuid = java.util.UUID.randomUUID(),
                name = "Templates",
                icon = app.keemobile.kotpass.constants.PredefinedIcon.Folder,
                entries = predefinedTemplates
            )
            
            withContext(Dispatchers.Default) {
                val updatedDb = db.modifyGroup(db.content.group.uuid) {
                    copy(groups = groups + templatesGroup!!)
                }
                withContext(Dispatchers.Main) {
                    _database.value = updatedDb
                    rebuildLookupMaps(updatedDb)
                    rebuildAllEntriesCache(updatedDb)
                    _hasUnsavedChanges.value = true
                }
            }
        }
        
        return templatesGroup
    }
    
    fun getTemplates(): List<Entry> {
        val db = _database.value ?: return emptyList()
        val templatesGroup = db.content.group.groups.find { it.name == "Templates" }
        return templatesGroup?.entries ?: emptyList()
    }
    
    fun deleteTemplate(entry: Entry) {
        viewModelScope.launch(Dispatchers.Default) {
            val db = _database.value ?: return@launch
            val templatesGroup = db.content.group.groups.find { it.name == "Templates" } ?: return@launch
            val updatedDb = db.modifyGroup(templatesGroup.uuid) {
                copy(entries = entries.filter { it.uuid != entry.uuid })
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                _hasUnsavedChanges.value = true
            }
        }
    }
    
    fun addTemplate(title: String, username: String?, pass: String?, url: String?, notes: String?, iconName: String, color: String, customFields: List<com.aistudio.vault.ui.CustomFieldData>, tags: List<String> = emptyList()) {
        val icon = try { app.keemobile.kotpass.constants.PredefinedIcon.valueOf(iconName) } catch (e: Exception) { app.keemobile.kotpass.constants.PredefinedIcon.Key }
        val fieldsMap = mutableMapOf<String, EntryValue>()
        fieldsMap[BasicField.Title()] = EntryValue.Plain(title)
        if (username != null) fieldsMap[BasicField.UserName()] = EntryValue.Plain(username)
        if (pass != null) fieldsMap[BasicField.Password()] = EntryValue.Encrypted(EncryptedValue.fromString(pass))
        if (url != null) fieldsMap[BasicField.Url()] = EntryValue.Plain(url)
        if (notes != null) fieldsMap[BasicField.Notes()] = EntryValue.Plain(notes)
        
        for (field in customFields) {
            if (field.isHidden) {
                fieldsMap[field.name] = EntryValue.Encrypted(EncryptedValue.fromString(field.value))
            } else {
                fieldsMap[field.name] = EntryValue.Plain(field.value)
            }
        }
        val newEntry = Entry(
            uuid = java.util.UUID.randomUUID(),
            icon = icon,
            tags = tags,
            backgroundColor = color, foregroundColor = "#FFFFFF",
            customData = mapOf("ThemeColor" to app.keemobile.kotpass.models.CustomDataValue(color)) + customFields.associate { "ShowCopyButton_${it.name}" to app.keemobile.kotpass.models.CustomDataValue(it.showCopyButton.toString()) },
            fields = EntryFields(fieldsMap)
        )
        viewModelScope.launch(Dispatchers.Default) {
            val templatesGroup = getOrCreateTemplatesGroup()
            val updatedDb = _database.value!!.modifyGroup(templatesGroup.uuid) {
                copy(entries = entries + newEntry)
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                _hasUnsavedChanges.value = true
            }
        }
    }
    
    fun createEntryFromTemplate(template: Entry) {
        viewModelScope.launch(Dispatchers.Default) {
            val db = _database.value ?: return@launch
            val currentGroup = _currentGroup.value ?: return@launch
            
            val newEntry = template.copy(uuid = java.util.UUID.randomUUID())
            val updatedDb = db.modifyGroup(currentGroup.uuid) {
                copy(entries = entries + newEntry)
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                _hasUnsavedChanges.value = true
            }
        }
    }
    
    fun duplicateEntry(entry: Entry) {
        val newFields = entry.fields.toMutableMap().apply {
            val titleField = app.keemobile.kotpass.constants.BasicField.Title()
            val oldTitle = get(titleField)?.content ?: "Unnamed"
            put(titleField, app.keemobile.kotpass.models.EntryValue.Plain("$oldTitle (Copy)"))
        }
        val newEntry = entry.copy(
            uuid = java.util.UUID.randomUUID(),
            fields = app.keemobile.kotpass.models.EntryFields(newFields)
        )
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val currentDb = _database.value ?: return@launch
            val parentUuid = findParentGroupUuidForEntry(currentDb.content.group, entry.uuid) ?: return@launch
            val updatedDb = currentDb.modifyGroup(parentUuid) {
                copy(entries = entries + newEntry)
            }
            if (updatedDb != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    _database.value = updatedDb
                    rebuildLookupMaps(updatedDb)
                    rebuildAllEntriesCache(updatedDb)
                    _hasUnsavedChanges.value = true
                    _currentGroup.value = findGroupById(updatedDb.content.group, _currentGroup.value!!.uuid) ?: updatedDb.content.group
                }
            }
        }
    }

    fun duplicateGroup(group: app.keemobile.kotpass.models.Group) {
        val newGroup = group.copy(
            uuid = java.util.UUID.randomUUID(),
            name = group.name + " (Copy)"
        )
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val currentGroupUuid = _currentGroup.value?.uuid ?: return@launch
            val updatedDb = _database.value?.modifyGroup(currentGroupUuid) {
                copy(groups = groups + newGroup)
            }
            if (updatedDb != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    _database.value = updatedDb
                    rebuildLookupMaps(updatedDb)
                    rebuildAllEntriesCache(updatedDb)
                    _hasUnsavedChanges.value = true
                    _currentGroup.value = updatedDb.getGroup { it.uuid == currentGroupUuid }?.second ?: _currentGroup.value
                }
            }
        }
    }

    fun deleteEntry(entry: Entry) {
        viewModelScope.launch(Dispatchers.Default) {
            val currentDb = _database.value ?: return@launch
            val parentUuid = findParentGroupUuidForEntry(currentDb.content.group, entry.uuid) ?: return@launch
            
            val updatedDb = currentDb.modifyGroup(parentUuid) {
                copy(entries = entries.filter { it.uuid != entry.uuid })
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                val cg = _currentGroup.value
                if (cg?.uuid == parentUuid) {
                    _currentGroup.value = cg.copy(entries = cg.entries.filter { it.uuid != entry.uuid })
                } else if (cg != null) {
                    _currentGroup.value = findGroupById(updatedDb.content.group, cg.uuid) ?: updatedDb.content.group
                }
                _hasUnsavedChanges.value = true
            }
        }
    }

    fun deleteGroup(group: Group) {
        viewModelScope.launch(Dispatchers.Default) {
            val currentDb = _database.value ?: return@launch
            val parentUuid = findParentGroupUuidForGroup(currentDb.content.group, group.uuid) ?: return@launch
            
            val updatedDb = currentDb.modifyGroup(parentUuid) {
                copy(groups = groups.filter { it.uuid != group.uuid })
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                val cg = _currentGroup.value
                if (cg?.uuid == parentUuid) {
                    _currentGroup.value = cg.copy(groups = cg.groups.filter { it.uuid != group.uuid })
                } else if (cg != null) {
                    _currentGroup.value = findGroupById(updatedDb.content.group, cg.uuid) ?: updatedDb.content.group
                }
                _hasUnsavedChanges.value = true
            }
        }
    }

    fun saveDatabase() {
        realSaveDatabase()
    }

    fun realSaveDatabase() {
        if (_isSaving.value) return
        val db = _database.value ?: return
        val uri = _dbUri.value ?: return

        _isSaving.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val tempFile = java.io.File(context.cacheDir, "temp_db_${System.currentTimeMillis()}.kdbx")
                java.io.FileOutputStream(tempFile).use { fos ->
                    db.encode(fos)
                }

                try {
                    val stream = try {
                        context.contentResolver.openOutputStream(uri, "wt")
                    } catch (e: SecurityException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } ?: context.contentResolver.openOutputStream(uri, "w")

                    if (stream != null) {
                        stream.use { outputStream ->
                            java.io.FileInputStream(tempFile).use { fis ->
                                fis.copyTo(outputStream)
                            }
                            outputStream.flush()
                        }
                    } else {
                        throw java.io.IOException("Failed to open file for writing. The storage provider may not allow overwriting.")
                    }
                } finally {
                    tempFile.delete()
                }

                val currentGroupUuid = _currentGroup.value?.uuid
                if (currentGroupUuid != null) {
                    val newGroup = db.getGroup { it.uuid == currentGroupUuid }?.second ?: db.content.group
                    withContext(Dispatchers.Main) {
                        _currentGroup.value = newGroup
                        _hasUnsavedChanges.value = false
                        _error.value = null
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        _hasUnsavedChanges.value = false
                        _error.value = null
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    _error.value = "Failed to save: ${e.localizedMessage ?: e.message ?: "Storage error"}"
                }
            } finally {
                withContext(Dispatchers.Main) {
                    _isSaving.value = false
                }
            }
        }
    }
    fun changeMasterPassword(newPass: String) {
        val db = _database.value ?: return
        viewModelScope.launch(Dispatchers.Default) {
            val newCreds = app.keemobile.kotpass.database.Credentials.from(app.keemobile.kotpass.cryptography.EncryptedValue.fromString(newPass))
            val updatedDb = when (db) {
                is app.keemobile.kotpass.database.KeePassDatabase.Ver4x -> db.copy(credentials = newCreds)
                is app.keemobile.kotpass.database.KeePassDatabase.Ver3x -> db.copy(credentials = newCreds)
            }
            if (settings.enableBiometrics.value) {
                com.aistudio.vault.data.CryptoHelper.savePassword(context, newPass)
            }
            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                currentMasterPassword = newPass
                _hasUnsavedChanges.value = true
            }
        }
    }

    fun isRootGroup(): Boolean {
        return _currentGroup.value?.uuid == _database.value?.content?.group?.uuid
    }
    
    fun lockDatabase() {
        if (settings.clipboardAutoClear.value) {
            try {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    clipboard.clearPrimaryClip()
                } else {
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        currentMasterPassword = null
        _database.value = null
        groupByIdMap = emptyMap()
        parentUuidMap = emptyMap()
        allEntriesCache = emptyList()
        _currentGroup.value = null
        _currentEntry.value = null
    }

    fun forgetDatabaseAndClearData() {
        try {
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                clipboard.clearPrimaryClip()
            } else {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        com.aistudio.vault.data.CryptoHelper.clearPassword(context)
        com.aistudio.vault.GlobalExceptionHandler.clearCrashLogs(context)
        settings.clearAll()

        currentMasterPassword = null
        _database.value = null
        groupByIdMap = emptyMap()
        parentUuidMap = emptyMap()
        allEntriesCache = emptyList()
        _currentGroup.value = null
        _currentEntry.value = null
        _dbUri.value = null
        _error.value = null
        _searchResults.value = emptyList()
        _searchQuery.value = ""
        _hasUnsavedChanges.value = false
    }



    fun updateEntry(
        title: String,
        username: String?,
        pass: String?,
        url: String?,
        notes: String?,
        iconName: String,
        color: String,
        customFields: List<com.aistudio.vault.ui.CustomFieldData>,
        tags: List<String> = emptyList()
    ) {
        val currentDb = _database.value ?: return
        val currentGroup = _currentGroup.value ?: return
        val entry = _currentEntry.value ?: return
        val parentUuid = findParentGroupUuidForEntry(currentDb.content.group, entry.uuid) ?: return

        val icon = try {
            app.keemobile.kotpass.constants.PredefinedIcon.valueOf(iconName)
        } catch (e: Exception) {
            app.keemobile.kotpass.constants.PredefinedIcon.Key
        }

        val fieldsMap = mutableMapOf<String, app.keemobile.kotpass.models.EntryValue>()
        fieldsMap[app.keemobile.kotpass.constants.BasicField.Title()] = app.keemobile.kotpass.models.EntryValue.Plain(title)
        if (username != null) fieldsMap[app.keemobile.kotpass.constants.BasicField.UserName()] = app.keemobile.kotpass.models.EntryValue.Plain(username)
        if (pass != null) fieldsMap[app.keemobile.kotpass.constants.BasicField.Password()] = app.keemobile.kotpass.models.EntryValue.Encrypted(app.keemobile.kotpass.cryptography.EncryptedValue.fromString(pass))
        if (url != null) fieldsMap[app.keemobile.kotpass.constants.BasicField.Url()] = app.keemobile.kotpass.models.EntryValue.Plain(url)
        if (notes != null) fieldsMap[app.keemobile.kotpass.constants.BasicField.Notes()] = app.keemobile.kotpass.models.EntryValue.Plain(notes)

        for (field in customFields) {
            if (field.isHidden) {
                fieldsMap[field.name] = app.keemobile.kotpass.models.EntryValue.Encrypted(app.keemobile.kotpass.cryptography.EncryptedValue.fromString(field.value))
            } else {
                fieldsMap[field.name] = app.keemobile.kotpass.models.EntryValue.Plain(field.value)
            }
        }

        val updatedEntry = entry.copy(
            icon = icon,
            tags = tags,
            backgroundColor = color, foregroundColor = "#FFFFFF",
            customData = entry.customData.toMutableMap().apply {
                put("ThemeColor", app.keemobile.kotpass.models.CustomDataValue(color))
                remove("Hide_UserName")
                remove("Hide_Password")
                remove("Hide_Url")
                remove("Hide_Notes")
            },
            fields = EntryFields(fieldsMap)
        )
        
        viewModelScope.launch(Dispatchers.Default) {
            // Remove old entry and add new entry
            val updatedDb = currentDb.modifyGroup(parentUuid) {
                copy(entries = entries.filter { it.uuid != entry.uuid } + updatedEntry)
            }

            withContext(Dispatchers.Main) {
                _database.value = updatedDb
                rebuildLookupMaps(updatedDb)
                rebuildAllEntriesCache(updatedDb)
                if (_currentGroup.value?.uuid == parentUuid) {
                    _currentGroup.value = _currentGroup.value?.copy(entries = _currentGroup.value!!.entries.filter { it.uuid != entry.uuid } + updatedEntry)
                } else {
                    _currentGroup.value = findGroupById(updatedDb.content.group, _currentGroup.value!!.uuid) ?: updatedDb.content.group
                }
                _currentEntry.value = updatedEntry
                _hasUnsavedChanges.value = true
            }
        }
    }


    fun getAvailableGroupDestinationsForEntry(entry: Entry): List<GroupDestination> {
        val db = _database.value ?: return emptyList()
        val root = db.content.group
        val parentUuid = parentUuidMap[entry.uuid]
        val result = mutableListOf<GroupDestination>()

        fun traverse(g: Group, path: String, depth: Int) {
            val currentPath = if (path.isEmpty()) g.name else "$path / ${g.name}"
            val isParent = (g.uuid == parentUuid)
            result.add(
                GroupDestination(
                    group = g,
                    path = currentPath,
                    depth = depth,
                    isCurrentParent = isParent,
                    isInvalid = isParent
                )
            )
            for (sub in g.groups) {
                traverse(sub, currentPath, depth + 1)
            }
        }

        traverse(root, "", 0)
        return result
    }

    fun getAvailableGroupDestinationsForGroup(groupToMove: Group): List<GroupDestination> {
        val db = _database.value ?: return emptyList()
        val root = db.content.group
        val parentUuid = parentUuidMap[groupToMove.uuid]
        val result = mutableListOf<GroupDestination>()

        val disallowedUuids = HashSet<UUID>()
        fun collectSubtree(g: Group) {
            disallowedUuids.add(g.uuid)
            for (sub in g.groups) {
                collectSubtree(sub)
            }
        }
        collectSubtree(groupToMove)

        fun traverse(g: Group, path: String, depth: Int) {
            val currentPath = if (path.isEmpty()) g.name else "$path / ${g.name}"
            val isDisallowed = g.uuid in disallowedUuids
            val isParent = g.uuid == parentUuid
            val isInvalid = isDisallowed || isParent

            result.add(
                GroupDestination(
                    group = g,
                    path = currentPath,
                    depth = depth,
                    isCurrentParent = isParent,
                    isInvalid = isInvalid
                )
            )
            for (sub in g.groups) {
                traverse(sub, currentPath, depth + 1)
            }
        }

        traverse(root, "", 0)
        return result
    }

    fun moveEntry(entry: Entry, targetGroupUuid: UUID, onComplete: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch(Dispatchers.Default) {
            val currentDb = _database.value ?: run {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Database not available") }
                return@launch
            }
            val root = currentDb.content.group
            val sourceParentUuid = findParentGroupUuidForEntry(root, entry.uuid) ?: run {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Source folder not found") }
                return@launch
            }
            if (sourceParentUuid == targetGroupUuid) {
                withContext(Dispatchers.Main) { onComplete?.invoke(true, "Already in this folder") }
                return@launch
            }
            val targetGroup = findGroupById(root, targetGroupUuid) ?: run {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Destination folder not found") }
                return@launch
            }

            try {
                val dbWithoutEntry = currentDb.modifyGroup(sourceParentUuid) {
                    copy(entries = entries.filter { it.uuid != entry.uuid })
                }
                val finalDb = dbWithoutEntry.modifyGroup(targetGroupUuid) {
                    copy(entries = entries + entry)
                }

                withContext(Dispatchers.Main) {
                    _database.value = finalDb
                    rebuildLookupMaps(finalDb)
                    rebuildAllEntriesCache(finalDb)
                    val cg = _currentGroup.value
                    if (cg != null) {
                        _currentGroup.value = findGroupById(finalDb.content.group, cg.uuid) ?: finalDb.content.group
                    }
                    if (_currentEntry.value?.uuid == entry.uuid) {
                        _currentEntry.value = entry
                    }
                    if (_searchQuery.value.isNotEmpty()) {
                        setSearchQuery(_searchQuery.value)
                    }
                    _hasUnsavedChanges.value = true
                    onComplete?.invoke(true, "Moved to ${targetGroup.name}")
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) { onComplete?.invoke(false, e.localizedMessage ?: "Failed to move entry") }
            }
        }
    }

    fun moveGroup(group: Group, targetGroupUuid: UUID, onComplete: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch(Dispatchers.Default) {
            val currentDb = _database.value ?: run {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Database not available") }
                return@launch
            }
            val root = currentDb.content.group
            if (group.uuid == root.uuid) {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Cannot move root folder") }
                return@launch
            }
            if (group.uuid == targetGroupUuid) {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Cannot move folder into itself") }
                return@launch
            }
            var isSubfolder = false
            var checkUuid: UUID? = targetGroupUuid
            while (checkUuid != null) {
                if (checkUuid == group.uuid) {
                    isSubfolder = true
                    break
                }
                checkUuid = parentUuidMap[checkUuid]
            }
            if (isSubfolder) {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Cannot move folder into its own subfolder") }
                return@launch
            }
            val sourceParentUuid = findParentGroupUuidForGroup(root, group.uuid) ?: run {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Source parent folder not found") }
                return@launch
            }
            if (sourceParentUuid == targetGroupUuid) {
                withContext(Dispatchers.Main) { onComplete?.invoke(true, "Already in this folder") }
                return@launch
            }
            val targetGroup = findGroupById(root, targetGroupUuid) ?: run {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Destination folder not found") }
                return@launch
            }

            try {
                val dbWithoutGroup = currentDb.modifyGroup(sourceParentUuid) {
                    copy(groups = groups.filter { it.uuid != group.uuid })
                }
                val finalDb = dbWithoutGroup.modifyGroup(targetGroupUuid) {
                    copy(groups = groups + group)
                }

                withContext(Dispatchers.Main) {
                    _database.value = finalDb
                    rebuildLookupMaps(finalDb)
                    rebuildAllEntriesCache(finalDb)
                    val cg = _currentGroup.value
                    if (cg != null) {
                        _currentGroup.value = findGroupById(finalDb.content.group, cg.uuid) ?: finalDb.content.group
                    }
                    _hasUnsavedChanges.value = true
                    onComplete?.invoke(true, "Moved to ${targetGroup.name}")
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) { onComplete?.invoke(false, e.localizedMessage ?: "Failed to move folder") }
            }
        }
    }

    private fun findParentGroupUuidForEntry(group: app.keemobile.kotpass.models.Group, entryUuid: java.util.UUID): java.util.UUID? {
        return parentUuidMap[entryUuid]
    }

    private fun findParentGroupUuidForEntry(entryUuid: java.util.UUID): java.util.UUID? {
        return parentUuidMap[entryUuid]
    }

    private fun findParentGroupUuidForGroup(group: app.keemobile.kotpass.models.Group, groupUuid: java.util.UUID): java.util.UUID? {
        return parentUuidMap[groupUuid]
    }

    private fun findParentGroupUuidForGroup(groupUuid: java.util.UUID): java.util.UUID? {
        return parentUuidMap[groupUuid]
    }
    
    private fun findGroupById(group: app.keemobile.kotpass.models.Group, uuid: java.util.UUID): app.keemobile.kotpass.models.Group? {
        return groupByIdMap[uuid]
    }

    private fun findGroupById(uuid: java.util.UUID): app.keemobile.kotpass.models.Group? {
        return groupByIdMap[uuid]
    }
}
