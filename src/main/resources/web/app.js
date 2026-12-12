const byId = (id) => document.getElementById(id);
const state = { patients: [], doctors: [], appointments: [], patientAppointments: [] };
let toastTimer;

function escapeHtml(value) {
    return String(value).replace(/[&<>"']/g, (character) => ({
        '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    })[character]);
}

async function request(path, options = {}) {
    const response = await fetch(path, options);
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || 'Something went wrong.');
    return data;
}

function formOptions(form, method = 'POST') {
    return {
        method,
        headers: { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' },
        body: new URLSearchParams(new FormData(form))
    };
}

function showToast(message) {
    const toast = byId('toast');
    toast.textContent = message;
    toast.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toast.classList.remove('show'), 2800);
}

function showFormMessage(id, message, success = false) {
    const element = byId(id);
    element.textContent = message;
    element.classList.toggle('visible', Boolean(message));
    element.classList.toggle('success', success);
}

function showAuth() {
    byId('auth-screen').hidden = false;
    byId('app-shell').hidden = true;
    byId('patient-portal').hidden = true;
}

async function openSession(session) {
    byId('auth-screen').hidden = true;
    if (session.role === 'admin') {
        byId('app-shell').hidden = false;
        byId('patient-portal').hidden = true;
        const name = session.name || 'Admin Desk';
        byId('sidebar-name').textContent = name;
        byId('sidebar-avatar').textContent = initials(name);
        byId('topbar-avatar').textContent = initials(name);
        await refreshData();
    } else {
        byId('app-shell').hidden = true;
        byId('patient-portal').hidden = false;
        byId('patient-account-name').textContent = session.name;
        byId('patient-welcome-name').textContent = session.name;
        await loadPatientPortal();
    }
}

function setAuthTab(tab) {
    document.querySelectorAll('[data-auth-tab]').forEach((button) => {
        const active = button.dataset.authTab === tab;
        button.classList.toggle('active', active);
        button.setAttribute('aria-selected', String(active));
    });
    byId('patient-auth-panel').hidden = tab !== 'patient';
    byId('admin-login-form').hidden = tab !== 'admin';
    showFormMessage('auth-message', '');
}

async function submitAuthForm(event, path) {
    event.preventDefault();
    const form = event.currentTarget;
    const button = form.querySelector('button[type="submit"]');
    button.disabled = true;
    showFormMessage('auth-message', '');
    try {
        const session = await request(path, formOptions(form));
        form.reset();
        await openSession(session);
    } catch (error) {
        showFormMessage('auth-message', error.message);
    } finally {
        button.disabled = false;
    }
}

function initials(name) {
    return name.replace(/^Dr\.\s*/i, '').split(/\s+/).slice(0, 2).map((part) => part[0] || '').join('').toUpperCase();
}

function renderDashboard(dashboard) {
    byId('patient-total').textContent = dashboard.patients;
    byId('appointment-total').textContent = dashboard.appointments;
    byId('doctor-total').textContent = dashboard.doctors;
    byId('upcoming-total').textContent = dashboard.upcoming;
}

function renderPatientRows() {
    const query = byId('patient-search').value.trim().toLowerCase();
    const patients = state.patients.filter((patient) =>
        [patient.name, patient.phone, patient.condition].some((value) => value.toLowerCase().includes(query))
    );
    byId('patient-rows').innerHTML = patients.length ? patients.map((patient) => `
        <tr>
            <td><div class="patient-cell"><span class="patient-avatar">${escapeHtml(initials(patient.name))}</span>${escapeHtml(patient.name)}</div></td>
            <td>${patient.age} / ${escapeHtml(patient.gender)}</td>
            <td>${escapeHtml(patient.phone)}</td>
            <td><span class="condition-tag">${escapeHtml(patient.condition)}</span></td>
            <td><div class="row-actions"><button class="edit-button" type="button" data-edit-patient="${patient.id}" aria-label="Edit ${escapeHtml(patient.name)}">Edit</button><button class="delete-button" type="button" data-delete-patient="${patient.id}" aria-label="Delete ${escapeHtml(patient.name)}">×</button></div></td>
        </tr>`).join('') : '<tr><td colspan="5" class="empty-state">No matching patients found.</td></tr>';
    byId('appointment-patient').innerHTML = '<option value="">Choose a patient</option>' + state.patients.map((patient) =>
        `<option value="${patient.id}">${escapeHtml(patient.name)}</option>`).join('');
}

function renderDoctors() {
    byId('team-count').textContent = `${state.doctors.length} specialists`;
    const showActions = !byId('app-shell').hidden;
    byId('doctor-list').innerHTML = state.doctors.length ? state.doctors.map((doctor) => `
        <article class="doctor-card"><div class="doctor-avatar">${escapeHtml(initials(doctor.name))}</div><div>
            <strong>${escapeHtml(doctor.name)}</strong><span>${escapeHtml(doctor.specialty)}</span><small>● ${escapeHtml(doctor.availability)}</small>
        </div>${showActions ? `<div class="doctor-actions"><button class="edit-button" type="button" data-edit-doctor="${doctor.id}" aria-label="Edit ${escapeHtml(doctor.name)}">Edit</button><button class="delete-button" type="button" data-delete-doctor="${doctor.id}" aria-label="Delete ${escapeHtml(doctor.name)}">×</button></div>` : ''}</article>`).join('') : '<div class="empty-state">No doctors found.</div>';
    byId('appointment-doctor').innerHTML = '<option value="">Choose a doctor</option>' + state.doctors.map((doctor) =>
        `<option value="${doctor.id}">${escapeHtml(doctor.name)} · ${escapeHtml(doctor.specialty)}</option>`).join('');
    byId('patient-appointment-doctor').innerHTML = '<option value="">Choose a doctor</option>' + state.doctors.map((doctor) =>
        `<option value="${doctor.id}">${escapeHtml(doctor.name)} · ${escapeHtml(doctor.specialty)}</option>`).join('');
    byId('patient-doctor-list').innerHTML = state.doctors.length ? state.doctors.map((doctor) => `
        <article class="doctor-card"><div class="doctor-avatar">${escapeHtml(initials(doctor.name))}</div><div>
            <strong>${escapeHtml(doctor.name)}</strong><span>${escapeHtml(doctor.specialty)}</span><small>● ${escapeHtml(doctor.availability)}</small>
        </div></article>`).join('') : '<div class="empty-state">No doctors found.</div>';
}

function renderPatientAppointments() {
    const appointments = state.patientAppointments;
    byId('patient-appointment-list').innerHTML = appointments.length ? appointments.map((appointment) => `
        <article class="patient-appointment">
            <div><strong>${escapeHtml(appointment.doctorName)}</strong><span>${escapeHtml(appointment.date)} · ${escapeHtml(appointment.time)}</span><small>${escapeHtml(appointment.reason)}</small></div>
            <span class="appointment-status ${escapeHtml(appointment.status)}">${escapeHtml(appointment.status)}</span>
        </article>`).join('') : '<div class="empty-state">You do not have any appointments yet.</div>';
}

function formatDate(dateString) {
    const date = new Date(`${dateString}T12:00:00`);
    return {
        day: new Intl.DateTimeFormat(undefined, { day: '2-digit' }).format(date),
        month: new Intl.DateTimeFormat(undefined, { month: 'short' }).format(date)
    };
}

function renderAppointments() {
    const sorted = [...state.appointments].sort((a, b) => `${a.date} ${a.time}`.localeCompare(`${b.date} ${b.time}`));
    const now = new Date(Date.now() - new Date().getTimezoneOffset() * 60000).toISOString().slice(0, 16);
    const upcoming = sorted.filter((appointment) => appointment.status === 'scheduled'
        && `${appointment.date}T${appointment.time}` >= now).slice(0, 4);
    byId('upcoming-list').innerHTML = upcoming.length ? upcoming.map((appointment) => {
        const date = formatDate(appointment.date);
        return `<div class="visit-item"><div class="visit-date"><strong>${date.day}</strong><small>${date.month}</small></div>
            <div class="visit-details"><strong>${escapeHtml(appointment.patientName)}</strong><span>${escapeHtml(appointment.doctorName)} · ${escapeHtml(appointment.reason)}</span></div>
            <span class="visit-time">${escapeHtml(appointment.time)}</span></div>`;
    }).join('') : '<div class="empty-state">No upcoming visits are scheduled.</div>';

    byId('appointment-rows').innerHTML = sorted.length ? sorted.map((appointment) => `
        <tr><td><div class="patient-cell"><span class="patient-avatar">${escapeHtml(initials(appointment.patientName))}</span>${escapeHtml(appointment.patientName)}</div></td>
            <td>${escapeHtml(appointment.doctorName)}</td><td>${escapeHtml(appointment.date)} · ${escapeHtml(appointment.time)}</td>
            <td>${escapeHtml(appointment.reason)}</td><td><select class="status-select" data-appointment-status="${appointment.id}" aria-label="Status for ${escapeHtml(appointment.patientName)}">
                ${['scheduled', 'completed', 'cancelled'].map((status) => `<option value="${status}" ${appointment.status === status ? 'selected' : ''}>${status[0].toUpperCase() + status.slice(1)}</option>`).join('')}
            </select></td></tr>`).join('') : '<tr><td colspan="5" class="empty-state">No appointments yet.</td></tr>';
}

async function refreshData() {
    const [dashboard, patients, doctors, appointments] = await Promise.all([
        request('/api/dashboard'), request('/api/patients'), request('/api/doctors'), request('/api/appointments')
    ]);
    state.patients = patients;
    state.doctors = doctors;
    state.appointments = appointments;
    renderDashboard(dashboard);
    renderPatientRows();
    renderDoctors();
    renderAppointments();
}

async function loadPatientPortal() {
    const [doctors, appointments] = await Promise.all([
        request('/api/doctors'), request('/api/patient/appointments')
    ]);
    state.doctors = doctors;
    state.patientAppointments = appointments;
    renderDoctors();
    renderPatientAppointments();
}

async function initializeAuth() {
    try {
        const session = await request('/api/auth/session');
        if (session.authenticated) {
            await openSession(session);
        } else {
            showAuth();
        }
    } catch (error) {
        showAuth();
        showFormMessage('auth-message', `Could not connect to CarePoint: ${error.message}`);
    }
}

function openEditDialog(resource, id) {
    const records = resource === 'patient' ? state.patients : state.doctors;
    const record = records.find((item) => item.id === Number(id));
    if (!record) {
        showToast('This record is no longer available.');
        return;
    }
    const fields = resource === 'patient'
        ? [
            { name: 'name', label: 'Full name', type: 'text', maxLength: 100 },
            { name: 'age', label: 'Age', type: 'number', min: 0, max: 130 },
            { name: 'gender', label: 'Gender', type: 'text', maxLength: 30 },
            { name: 'phone', label: 'Phone', type: 'tel', maxLength: 40 },
            { name: 'condition', label: 'Condition / visit reason', type: 'text', maxLength: 120 }
        ]
        : [
            { name: 'name', label: 'Full name', type: 'text', maxLength: 100 },
            { name: 'specialty', label: 'Specialty', type: 'text', maxLength: 100 },
            { name: 'availability', label: 'Availability', type: 'text', maxLength: 80 }
        ];
    byId('edit-title').textContent = `Edit ${resource}`;
    byId('edit-fields').innerHTML = fields.map((field) => `
        <label class="field">${field.label}<input name="${field.name}" type="${field.type}" maxlength="${field.maxLength || 3}" ${field.min === undefined ? '' : `min="${field.min}" max="${field.max}"`} value="${escapeHtml(record[field.name])}" required></label>
    `).join('');
    byId('edit-form').dataset.resource = resource;
    byId('edit-form').dataset.recordId = record.id;
    showFormMessage('edit-message', '');
    byId('edit-dialog').showModal();
    byId('edit-fields').querySelector('input').focus();
}

document.querySelectorAll('[data-auth-tab]').forEach((button) => {
    button.addEventListener('click', () => setAuthTab(button.dataset.authTab));
});

document.querySelectorAll('[data-auth-view]').forEach((button) => {
    button.addEventListener('click', () => {
        const showRegister = button.dataset.authView === 'register';
        byId('patient-login-form').hidden = showRegister;
        byId('patient-register-form').hidden = !showRegister;
        showFormMessage('auth-message', '');
    });
});

byId('patient-login-form').addEventListener('submit', (event) => submitAuthForm(event, '/api/auth/patient/login'));
byId('patient-register-form').addEventListener('submit', (event) => submitAuthForm(event, '/api/auth/patient/register'));
byId('admin-login-form').addEventListener('submit', (event) => submitAuthForm(event, '/api/auth/admin/login'));

document.querySelectorAll('[data-logout]').forEach((button) => {
    button.addEventListener('click', async () => {
        button.disabled = true;
        try {
            await request('/api/auth/logout', { method: 'POST' });
            showAuth();
            setAuthTab('patient');
            byId('patient-login-form').hidden = false;
            byId('patient-register-form').hidden = true;
            showFormMessage('auth-message', 'You have signed out.', true);
        } catch (error) {
            showToast(error.message);
        } finally {
            button.disabled = false;
        }
    });
});

byId('patient-search').addEventListener('input', renderPatientRows);

document.querySelectorAll('[data-close-edit]').forEach((button) => {
    button.addEventListener('click', () => byId('edit-dialog').close());
});

byId('edit-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const form = event.currentTarget;
    const button = form.querySelector('button[type="submit"]');
    const resource = form.dataset.resource;
    button.disabled = true;
    showFormMessage('edit-message', '');
    try {
        await request(`/api/${resource}s/${form.dataset.recordId}`, formOptions(form, 'PUT'));
        byId('edit-dialog').close();
        await refreshData();
        showToast(`${resource === 'patient' ? 'Patient' : 'Doctor'} updated successfully.`);
    } catch (error) {
        showFormMessage('edit-message', error.message);
    } finally {
        button.disabled = false;
    }
});

byId('patient-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const form = event.currentTarget;
    const button = form.querySelector('button[type="submit"]');
    button.disabled = true;
    showFormMessage('patient-message', '');
    try {
        await request('/api/patients', formOptions(form));
        form.reset();
        await refreshData();
        showFormMessage('patient-message', 'Patient registered successfully.', true);
        showToast('Patient added to the directory.');
    } catch (error) {
        showFormMessage('patient-message', error.message);
    } finally {
        button.disabled = false;
    }
});

byId('doctor-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const form = event.currentTarget;
    const button = form.querySelector('button[type="submit"]');
    button.disabled = true;
    showFormMessage('doctor-message', '');
    try {
        await request('/api/doctors', formOptions(form));
        form.reset();
        await refreshData();
        showFormMessage('doctor-message', 'Doctor added successfully.', true);
        showToast('Doctor added to the directory.');
    } catch (error) {
        showFormMessage('doctor-message', error.message);
    } finally {
        button.disabled = false;
    }
});

byId('appointment-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const form = event.currentTarget;
    const button = form.querySelector('button[type="submit"]');
    button.disabled = true;
    showFormMessage('appointment-message', '');
    try {
        await request('/api/appointments', formOptions(form));
        form.reset();
        byId('appointment-date').min = new Date().toISOString().slice(0, 10);
        form.querySelector('[name="time"]').value = '09:00';
        await refreshData();
        showToast('Appointment scheduled successfully.');
    } catch (error) {
        showFormMessage('appointment-message', error.message);
    } finally {
        button.disabled = false;
    }
});

byId('patient-appointment-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const form = event.currentTarget;
    const button = form.querySelector('button[type="submit"]');
    button.disabled = true;
    showFormMessage('patient-appointment-message', '');
    try {
        await request('/api/patient/appointments', formOptions(form));
        form.reset();
        form.querySelector('[name="time"]').value = '09:00';
        byId('patient-appointment-date').min = new Date(Date.now() - new Date().getTimezoneOffset() * 60000).toISOString().slice(0, 10);
        await loadPatientPortal();
        showFormMessage('patient-appointment-message', 'Appointment scheduled successfully.', true);
    } catch (error) {
        showFormMessage('patient-appointment-message', error.message);
    } finally {
        button.disabled = false;
    }
});

document.addEventListener('click', async (event) => {
    const editButton = event.target.closest('[data-edit-patient], [data-edit-doctor]');
    if (editButton) {
        const resource = editButton.hasAttribute('data-edit-patient') ? 'patient' : 'doctor';
        openEditDialog(resource, editButton.dataset[`edit${resource[0].toUpperCase()}${resource.slice(1)}`]);
        return;
    }
    const button = event.target.closest('[data-delete-patient], [data-delete-doctor]');
    if (!button) return;
    const resource = button.hasAttribute('data-delete-patient') ? 'patient' : 'doctor';
    const id = button.dataset[`delete${resource[0].toUpperCase()}${resource.slice(1)}`];
    const prompt = resource === 'patient'
        ? 'Remove this patient from the directory? Their appointments will also be deleted.'
        : 'Remove this doctor from the directory? Doctors with existing appointments cannot be removed.';
    if (!window.confirm(prompt)) return;
    button.disabled = true;
    try {
        await request(`/api/${resource}s/${id}`, { method: 'DELETE' });
        await refreshData();
        showToast(`${resource === 'patient' ? 'Patient' : 'Doctor'} removed from the directory.`);
    } catch (error) {
        showToast(error.message);
        button.disabled = false;
    }
});

document.addEventListener('change', async (event) => {
    const select = event.target.closest('[data-appointment-status]');
    if (!select) return;
    select.disabled = true;
    try {
        await request(`/api/appointments/${select.dataset.appointmentStatus}/status`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' },
            body: new URLSearchParams({ status: select.value })
        });
        await refreshData();
        showToast('Appointment status updated.');
    } catch (error) {
        showToast(error.message);
        select.disabled = false;
    }
});

const today = new Date();
byId('today-label').textContent = new Intl.DateTimeFormat(undefined, { weekday: 'short', month: 'short', day: 'numeric' }).format(today);
byId('appointment-date').min = new Date(Date.now() - new Date().getTimezoneOffset() * 60000).toISOString().slice(0, 10);
byId('patient-appointment-date').min = new Date(Date.now() - new Date().getTimezoneOffset() * 60000).toISOString().slice(0, 10);
initializeAuth();