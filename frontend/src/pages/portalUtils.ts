export function homeForRoles(roles: readonly string[]): string {
  const staffRoles = ['researcher_analyst', 'clinician_reviewer', 'ml_operator', 'system_admin'];
  if (roles.some((role) => staffRoles.includes(role))) return '/workspace';
  if (roles.includes('patient')) return '/patient-portal';
  return '/access-required';
}
